#!/usr/bin/env python3
"""CN 日线补数（本周轮）— 新浪 → sqlite NONE 口径，只补 db_max 之后的新日期。

背景（2026-10-30）：腾讯 fqkline 被 WAF 拦死（HTTP 501）、百度 hit risk（403）、
东财 push2his 时通时堵，应用内三条补数链全堵（`DataCollector` 对已有 raw 基准的
代码只等腾讯恢复，不回退 Baidu）。新浪 money 接口存活，本脚本按既有 pass 系列
（`backfill_cn_kline_sina*.py`）的做法直写库，只补 `trade_date > db_max`。

三个坑沿用既有结论：
  ① 库内 volume 是**混合单位**（部分按手、部分按股），逐股在重叠区探测，
     固定 /100 会把价格正确的股票误判为 mismatch；
  ② 新浪有**惩罚窗口** — 默认 1.2s 间隔；连续空/异常即降速并长睡，勿硬闯；
  ③ 价格零容忍（重叠区 OHLC 偏离 >0.1% 即跳过）——新浪是前复权，除权后历史价
     会整体漂移，这类股票留待腾讯/东财恢复，不猜。

补完后必须：
  1. 本脚本刷新 `data_coverage` 的 DAILY 行（应用据此判断落后）；
  2. `POST /api/data/periods/rebuild?market=CN` 重建周/月线。

用法：
  python3 backfill_cn_kline_sina_week.py [TARGET_DATE] [PACING_SECONDS] [LIMIT]
默认 TARGET_DATE=2026-10-30、PACING=1.2、LIMIT=0(全部)。LIMIT 仅供小样本试跑。
"""
import json
import sqlite3
import sys
import time
import urllib.request

import os
DB = os.path.expanduser('~/.free-harness/store/sqlite/harness.db')
if not os.path.exists(DB):  # 2026-11-06 改名前的旧部署
    DB = os.path.expanduser('~/.free-harness/store/sqlite/freeway.db')
UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}
TARGET_DATE = sys.argv[1] if len(sys.argv) > 1 else '2026-10-30'
PACING = float(sys.argv[2]) if len(sys.argv) > 2 else 1.2
LIMIT = int(sys.argv[3]) if len(sys.argv) > 3 else 0
DATALEN = 30


def symbol(code):
    if code.startswith('6'):
        return 'sh' + code
    if code.startswith('4') or code.startswith('8') or code.startswith('92'):
        return 'bj' + code
    return 'sz' + code


def fetch(code, datalen=DATALEN, retries=3):
    url = ("https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
           f"CN_MarketData.getKLineData?symbol={symbol(code)}&scale=240&ma=no&datalen={datalen}")
    last = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=20) as r:
                return json.load(r)
        except Exception as e:  # noqa: BLE001 - 网络异常一律重试
            last = e
            time.sleep(3.0 * (attempt + 1))
    raise last


def refresh_coverage(cur, code):
    cur.execute(
        "DELETE FROM data_coverage WHERE market='CN' AND code=? AND period='DAILY' AND adjust='NONE'",
        (code,))
    cur.execute(
        "INSERT OR REPLACE INTO data_coverage"
        " (market, code, period, adjust, first_date, last_date, bars, updated_at)"
        " SELECT market, code, 'DAILY', 'NONE', MIN(trade_date), MAX(trade_date), COUNT(*),"
        "  datetime('now','localtime')"
        " FROM kline_daily WHERE market='CN' AND code=? GROUP BY market, code",
        (code,))


def main():
    conn = sqlite3.connect(DB, timeout=60)
    cur = conn.cursor()
    cur.execute(
        "SELECT code, MAX(trade_date) FROM kline_daily WHERE market='CN' "
        "GROUP BY code HAVING MAX(trade_date) < ? ORDER BY code"
        + (f" LIMIT {LIMIT}" if LIMIT > 0 else ""), (TARGET_DATE,))
    stale = cur.fetchall()
    print(f'待补: {len(stale)} 只 (target={TARGET_DATE}, pacing={PACING}s)', flush=True)
    if not stale:
        return

    stats = {'filled': 0, 'bars': 0, 'uptodate': 0, 'suspended': 0,
             'pbad': 0, 'err': 0, 'bad': []}
    t0 = time.time()
    empty_streak = 0
    pacing = PACING

    for i, (code, db_max) in enumerate(stale, 1):
        try:
            rows = fetch(code)
        except Exception as e:  # noqa: BLE001
            stats['err'] += 1
            empty_streak += 1
            print(f'  [{i}] {code} 拉取失败: {type(e).__name__} (db_max={db_max})', flush=True)
            if empty_streak >= 3:
                print('  连续失败 → 长睡 90s 并降速', flush=True)
                time.sleep(90)
                pacing = min(pacing * 1.5, 4.0)
                empty_streak = 0
            time.sleep(pacing)
            continue

        if not rows:
            stats['suspended'] += 1
            empty_streak += 1
            if empty_streak >= 3:
                print('  连续空返回 → 长睡 90s 并降速', flush=True)
                time.sleep(90)
                pacing = min(pacing * 1.5, 4.0)
                empty_streak = 0
            time.sleep(pacing)
            continue
        empty_streak = 0

        sina = []
        for r in rows:
            d = str(r.get('day', ''))[:10]
            if len(d) != 10:
                continue
            try:
                sina.append((d, float(r['open']), float(r['high']), float(r['low']),
                             float(r['close']), float(r['volume'])))
            except (KeyError, ValueError):
                continue
        if not sina:
            stats['err'] += 1
            time.sleep(pacing)
            continue

        fresh = [x for x in sina if x[0] > db_max]
        if not fresh:
            stats['uptodate'] += 1   # 新浪本身没有更新（停牌/退市）
            time.sleep(pacing)
            continue

        cur.execute(
            "SELECT trade_date, open, high, low, close, volume FROM kline_daily "
            "WHERE market='CN' AND code=? ORDER BY trade_date DESC LIMIT 40", (code,))
        db = {r[0]: r[1:] for r in cur.fetchall()}
        checked = pbad = lot = share = 0
        for d, o, h, l, c, v in sina:
            if d not in db:
                continue
            checked += 1
            do, dh, dl, dc, dv = db[d]
            if not (abs(o - do) / do < 0.001 and abs(h - dh) / dh < 0.001
                    and abs(l - dl) / dl < 0.001 and abs(c - dc) / dc < 0.001):
                pbad += 1
            elif abs(round(v / 100) - dv) <= max(1, dv * 0.005):
                lot += 1
            elif abs(v - dv) <= max(1, dv * 0.005):
                share += 1
        if pbad or (checked and lot == 0 and share == 0):
            stats['pbad'] += 1
            stats['bad'].append(code)
            if stats['pbad'] <= 20:
                print(f'  [{i}] {code} 重叠价不一致 pbad={pbad}/{checked} — 跳过(待源恢复)', flush=True)
            time.sleep(pacing)
            continue

        div = 100 if lot >= share else 1
        cur.executemany(
            "INSERT OR IGNORE INTO kline_daily"
            " (market, code, trade_date, open, high, low, close, volume, amount, adjust)"
            " VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, 0, 'NONE')",
            [(code, d, o, h, l, c, round(v / div)) for d, o, h, l, c, v in fresh])
        refresh_coverage(cur, code)
        conn.commit()
        stats['filled'] += 1
        stats['bars'] += len(fresh)
        if i % 25 == 0:
            el = time.time() - t0
            eta = el / i * (len(stale) - i) / 60
            print(f'  进度 {i}/{len(stale)} | 补 {stats["filled"]} 只(+{stats["bars"]}bar) '
                  f'已最新 {stats["uptodate"]} 停牌 {stats["suspended"]} '
                  f'价差 {stats["pbad"]} 异常 {stats["err"]} | {el/60:.0f}min ETA {eta:.0f}min',
                  flush=True)
        time.sleep(pacing)

    conn.commit()
    conn.close()
    print(f'\n完成: 实补 {stats["filled"]} 只 (+{stats["bars"]} 根), 本就最新 {stats["uptodate"]}, '
          f'停牌/退市 {stats["suspended"]}, 价差跳过 {stats["pbad"]}, 异常 {stats["err"]}, '
          f'耗时 {(time.time()-t0)/60:.0f}min', flush=True)
    if stats['bad']:
        print('价差跳过清单: ' + ','.join(stats['bad']), flush=True)


if __name__ == '__main__':
    main()
