#!/usr/bin/env python3
"""CN 日线补数 — 新浪 money 源（活着的源）→ sqlite NONE 口径。

背景：腾讯/百度/东财历史K线全部不可用，仅新浪 money.finance.sina.com.cn 存活。
安全规则（逐股）：
  1. 只补 trade_date > 该股库内 MAX(trade_date) 的缺失日期，不动已有行；
  2. 重叠区校验：库内与新浪共有的最近日期，OHLC 须一致（<0.1%）且
     volume 满足 round(sina/100) ≈ db（新浪按股、库内按手）。不一致 → 跳过该股
     （可能是前复权口径差异或除权，留待腾讯恢复，避免污染 raw 序列）；
  3. 新行 amount=0（与 App 新浪路径 TickBar 无 amount 的行为一致）。
"""
import json
import sqlite3
import sys
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

import os
import sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from harness_layout import market_db

DB = str(market_db())
# 可经环境变量覆盖（默认值保留历史用法）；WORKERS=1 + SLEEP>0 = 慢速模式，
# 绕开新浪 burst ≥3 worker 的 ~10 分钟惩罚窗口（AGENTS.md Operations）
TARGET_DATE = os.environ.get('TARGET_DATE', '2026-10-14')
WORKERS = int(os.environ.get('WORKERS', '4'))
SLEEP_MS = int(os.environ.get('SLEEP_MS', '0'))
UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}


def sina_kline(code, datalen=500, retries=3):
    prefix = 'sh' if code.startswith('6') else ('bj' if code.startswith('92') else 'sz')
    url = (f"https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
           f"CN_MarketData.getKLineData?symbol={prefix}{code}&scale=240&ma=no&datalen={datalen}")
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=15) as r:
                return json.load(r)
        except Exception as e:
            if attempt == retries - 1:
                raise
            time.sleep(1.5 * (attempt + 1))


def load_stale():
    conn = sqlite3.connect(DB)
    cur = conn.cursor()
    cur.execute(
        "SELECT code, MAX(trade_date) FROM kline_daily WHERE market='CN' "
        "GROUP BY code HAVING MAX(trade_date) < ? ORDER BY code", (TARGET_DATE,))
    rows = cur.fetchall()
    conn.close()
    return rows


def process(code, db_max):
    """返回 (inserted, skipped_reason)。skipped_reason 为 None 表示成功。"""
    try:
        rows = sina_kline(code)
    except Exception as e:
        return 0, f'fetch:{type(e).__name__}'
    if not rows:
        return 0, 'empty'

    sina = []
    for r in rows:
        d = r.get('day', '')[:10]
        if len(d) != 10:
            continue
        try:
            sina.append((d, float(r['open']), float(r['high']), float(r['low']),
                         float(r['close']), float(r['volume'])))
        except (KeyError, ValueError):
            continue

    fresh = [x for x in sina if x[0] > db_max]
    if not fresh:
        return 0, 'no-new'

    # 重叠校验（逐股防复权污染）：库内最近 40 天 vs 新浪
    conn = sqlite3.connect(DB, timeout=30)
    cur = conn.cursor()
    cur.execute(
        "SELECT trade_date, open, high, low, close, volume FROM kline_daily "
        "WHERE code=? AND trade_date>=? ORDER BY trade_date DESC LIMIT 40",
        (code, db_max))
    db = {r[0]: r[1:] for r in cur.fetchall()}
    checked = bad = 0
    for d, o, h, l, c, v in sina:
        if d not in db:
            continue
        checked += 1
        do, dh, dl, dc, dv = db[d]
        expected = v if code.startswith('688') else round(v / 100)
        vol_ok = abs(expected - dv) <= max(1, dv * 0.01)
        if not (abs(o - do) / do < 0.001 and abs(h - dh) / dh < 0.001
                and abs(l - dl) / dl < 0.001 and abs(c - dc) / dc < 0.001 and vol_ok):
            bad += 1
    if checked > 0 and bad > 0:
        conn.close()
        return 0, f'mismatch:{bad}/{checked}'

    cur.executemany(
        "INSERT OR IGNORE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust) "
        "VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, 0, 'NONE')",
        [(code, d, o, h, l, c, v if code.startswith('688') else round(v / 100))
         for d, o, h, l, c, v in fresh])
    # 覆盖账本同步（与 KlineStore.refreshCoverageLocked 同语义）：不刷 = 账本滞后，
    # 后续采集把已 fresh 的股票误判为 stale 反复重采（真实事故：3778 只账本停 11-09）
    cur.execute(
        "DELETE FROM data_coverage WHERE market='CN' AND code=? AND period='DAILY' AND adjust='NONE'",
        (code,))
    cur.execute(
        "INSERT OR REPLACE INTO data_coverage "
        "(market, code, period, adjust, first_date, last_date, bars) "
        "SELECT market, code, 'DAILY', 'NONE', MIN(trade_date), MAX(trade_date), COUNT(*) "
        "FROM kline_daily WHERE market='CN' AND code=? GROUP BY market, code", (code,))
    conn.commit()
    n = cur.rowcount if cur.rowcount and cur.rowcount > 0 else len(fresh)
    conn.close()
    return len(fresh), None


def main():
    stale = load_stale()
    print(f'待补股票: {len(stale)} 只 (最新 < {TARGET_DATE})', flush=True)
    t0 = time.time()
    stats = {'ok': 0, 'bars': 0, 'skip': 0, 'fail': 0}
    skips = {}
    lock_skip = __import__('threading').Lock()

    def job(item):
        code, db_max = item
        if SLEEP_MS > 0:
            time.sleep(SLEEP_MS / 1000.0)
        try:
            n, reason = process(code, db_max)
        except Exception as e:
            n, reason = 0, f'ex:{type(e).__name__}'
        with lock_skip:
            if reason is None:
                stats['ok'] += 1
                stats['bars'] += n
            elif reason.startswith('mismatch'):
                stats['skip'] += 1
                skips[reason.split(':')[0]] = skips.get(reason.split(':')[0], 0) + 1
            else:
                stats['fail'] += 1
                skips[reason] = skips.get(reason, 0) + 1

    done = 0
    with ThreadPoolExecutor(max_workers=WORKERS) as ex:
        for _ in ex.map(job, stale):
            done += 1
            if done % 200 == 0:
                el = time.time() - t0
                print(f'  进度 {done}/{len(stale)} | 成功 {stats["ok"]} 新bar {stats["bars"]} '
                      f'| 跳过 {stats["skip"]} 失败 {stats["fail"]} | {el:.0f}s', flush=True)

    print(f'\n完成: 成功 {stats["ok"]} 只, 写入 {stats["bars"]} 根新bar, '
          f'跳过(复权风险) {stats["skip"]} 只, 失败 {stats["fail"]} 只, 耗时 {time.time()-t0:.0f}s', flush=True)
    if skips:
        print('跳过/失败原因分布:', dict(sorted(skips.items(), key=lambda x: -x[1])[:10]), flush=True)


if __name__ == '__main__':
    main()
