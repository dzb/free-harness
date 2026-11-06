#!/usr/bin/env python3
"""CN 日线补数 Pass 2 — 量纲自动探测（股/手混合单位的库）。

Pass 1 教训：库内 volume 存在混合单位（部分股票按股、部分按手），
固定 /100 假设把 1104 只价格完全正确的股票误判为 mismatch。
本版逐股探测：重叠区 volume 若 ≈ sina/100 → 手口径；若 ≈ sina → 股口径。
价格零容忍：OHLC 任一偏离 >0.1% → 跳过（真实复权差异，留待腾讯恢复）。
"""
import json
import sqlite3
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor

import os
DB = os.path.expanduser('~/.free-harness/store/sqlite/harness.db')
if not os.path.exists(DB):  # 2026-11-06 改名前的旧部署
    DB = os.path.expanduser('~/.free-harness/store/sqlite/freeway.db')
TARGET_DATE = '2026-10-14'
UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}


def sina_kline(code, datalen=500, retries=6):
    prefix = 'sh' if code.startswith('6') else 'sz'
    url = (f"https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
           f"CN_MarketData.getKLineData?symbol={prefix}{code}&scale=240&ma=no&datalen={datalen}")
    for attempt in range(retries):
        time.sleep(1.2)
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=20) as r:
                return json.load(r)
        except Exception:
            if attempt == retries - 1:
                raise
            time.sleep(3.0 * (attempt + 1))


def process(code, db_max):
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

    conn = sqlite3.connect(DB, timeout=30)
    cur = conn.cursor()
    cur.execute(
        "SELECT trade_date, open, high, low, close, volume FROM kline_daily "
        "WHERE code=? ORDER BY trade_date DESC LIMIT 30", (code,))
    db = {r[0]: r[1:] for r in cur.fetchall()}

    # 重叠区：价格必须零差异；量纲探测
    checked = price_bad = vol_lot = vol_share = vol_bad = 0
    for d, o, h, l, c, v in sina:
        if d not in db:
            continue
        checked += 1
        do, dh, dl, dc, dv = db[d]
        if not (abs(o - do) / do < 0.001 and abs(h - dh) / dh < 0.001
                and abs(l - dl) / dl < 0.001 and abs(c - dc) / dc < 0.001):
            price_bad += 1
            continue
        if abs(round(v / 100) - dv) <= max(1, dv * 0.005):
            vol_lot += 1
        elif abs(v - dv) <= max(1, dv * 0.005):
            vol_share += 1
        else:
            vol_bad += 1
    if price_bad > 0 or (checked and vol_lot == 0 and vol_share == 0):
        conn.close()
        return 0, f'price:{price_bad}/{checked}' if price_bad else f'vol:{vol_bad}/{checked}'
    unit_div = 100 if vol_lot >= vol_share else 1
    if checked == 0:
        unit_div = 100  # 无重叠可校验: 保守按手(多数老数据口径)

    cur.executemany(
        "INSERT OR IGNORE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust) "
        "VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, 0, 'NONE')",
        [(code, d, o, h, l, c, round(v / unit_div)) for d, o, h, l, c, v in fresh])
    conn.commit()
    conn.close()
    return len(fresh), None


def main():
    conn = sqlite3.connect(DB)
    cur = conn.cursor()
    cur.execute(
        "SELECT code, MAX(trade_date) FROM kline_daily WHERE market='CN' "
        "GROUP BY code HAVING MAX(trade_date) < ? ORDER BY code", (TARGET_DATE,))
    stale = cur.fetchall()
    conn.close()
    print(f'Pass4 待补: {len(stale)} 只', flush=True)
    t0 = time.time()
    stats = {'ok': 0, 'bars': 0, 'skip': 0, 'fail': 0}
    reasons = {}
    lock = threading.Lock()

    def job(item):
        code, db_max = item
        try:
            n, reason = process(code, db_max)
        except Exception as e:
            n, reason = 0, f'ex:{type(e).__name__}'
        with lock:
            if reason is None:
                stats['ok'] += 1
                stats['bars'] += n
            elif reason.startswith('price') or reason.startswith('vol'):
                stats['skip'] += 1
            else:
                stats['fail'] += 1
            if reason is not None:
                key = reason.split(':')[0]
                reasons[key] = reasons.get(key, 0) + 1

    done = 0
    with ThreadPoolExecutor(max_workers=1) as ex:
        for _ in ex.map(job, stale):
            done += 1
            if done % 200 == 0:
                print(f'  进度 {done}/{len(stale)} | 成功 {stats["ok"]} 新bar {stats["bars"]} '
                      f'| 跳过 {stats["skip"]} 失败 {stats["fail"]} | {time.time()-t0:.0f}s', flush=True)

    print(f'\nPass4 完成: 成功 {stats["ok"]} 只, 写入 {stats["bars"]} 根, '
          f'跳过 {stats["skip"]}, 失败 {stats["fail"]}, 耗时 {time.time()-t0:.0f}s', flush=True)
    print('原因分布:', dict(sorted(reasons.items(), key=lambda x: -x[1])), flush=True)


if __name__ == '__main__':
    main()
