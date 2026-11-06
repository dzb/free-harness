#!/usr/bin/env python3
"""CN 日线补数 Pass5 — 停牌甄别 + 补尽剩余。

对仍陈旧股票逐只探针（datalen=5, 2s 间隔，避免新浪惩罚窗口）：
  - sina最新 <= db_max  → 停牌/无新数据，标记 expected，不强补
  - sina最新 >  db_max  → 可补，立即用 datalen=500 全量补（量纲探测同 Pass2）
"""
import json
import sqlite3
import time
import urllib.request

import os
DB = os.path.expanduser('~/.free-harness/store/sqlite/harness.db')
if not os.path.exists(DB):  # 2026-11-06 改名前的旧部署
    DB = os.path.expanduser('~/.free-harness/store/sqlite/freeway.db')
TARGET_DATE = '2026-10-14'
UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}


def fetch(code, datalen):
    prefix = 'sh' if code.startswith('6') else 'sz'
    url = ("https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
           f"CN_MarketData.getKLineData?symbol={prefix}{code}&scale=240&ma=no&datalen={datalen}")
    req = urllib.request.Request(url, headers=UA)
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                return json.load(r)
        except Exception:
            if attempt == 2:
                raise
            time.sleep(5)


def main():
    conn = sqlite3.connect(DB, timeout=30)
    cur = conn.cursor()
    cur.execute(
        "SELECT code, MAX(trade_date) FROM kline_daily WHERE market='CN' "
        "GROUP BY code HAVING MAX(trade_date) < ? ORDER BY code", (TARGET_DATE,))
    stale = cur.fetchall()
    print(f'Pass5 待甄别: {len(stale)} 只', flush=True)

    stats = {'filled': 0, 'bars': 0, 'suspended': 0, 'err': 0}
    t0 = time.time()
    for i, (code, db_max) in enumerate(stale, 1):
        try:
            probe = fetch(code, 5)
        except Exception:
            stats['err'] += 1
            print(f'  [{i}] {code} 探针失败(db_max={db_max})', flush=True)
            time.sleep(2)
            continue
        if not probe:
            # 新浪完全无数据 → 长期停牌/退市, 记录
            stats['suspended'] += 1
            time.sleep(2)
            continue
        sina_latest = probe[-1].get('day', '')[:10]
        if sina_latest <= db_max:
            stats['suspended'] += 1
            time.sleep(2)
            continue

        # 可补 → 全量拉取并补写（量纲探测）
        try:
            rows = fetch(code, 500)
        except Exception:
            stats['err'] += 1
            time.sleep(2)
            continue
        if not rows:
            stats['err'] += 1
            continue
        sina = []
        for r in rows:
            d = r.get('day', '')[:10]
            if len(d) != 10:
                continue
            sina.append((d, float(r['open']), float(r['high']), float(r['low']),
                         float(r['close']), float(r['volume'])))
        fresh = [x for x in sina if x[0] > db_max]

        cur.execute(
            "SELECT trade_date, open, high, low, close, volume FROM kline_daily "
            "WHERE code=? ORDER BY trade_date DESC LIMIT 30", (code,))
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
            print(f'  [{i}] {code} 价格不一致, 跳过', flush=True)
            stats['err'] += 1
            time.sleep(2)
            continue
        div = 100 if lot >= share else 1
        cur.executemany(
            "INSERT OR IGNORE INTO kline_daily (market, code, trade_date, open, high, low, close, volume, amount, adjust) "
            "VALUES ('CN', ?, ?, ?, ?, ?, ?, ?, 0, 'NONE')",
            [(code, d, o, h, l, c, round(v / div)) for d, o, h, l, c, v in fresh])
        conn.commit()
        stats['filled'] += 1
        stats['bars'] += len(fresh)
        time.sleep(2)
        if i % 40 == 0:
            print(f'  进度 {i}/{len(stale)} | 补 {stats["filled"]} 只(+{stats["bars"]}bar) '
                  f'停牌甄别 {stats["suspended"]} 异常 {stats["err"]} | {time.time()-t0:.0f}s', flush=True)

    conn.close()
    print(f'\nPass5 完成: 实补 {stats["filled"]} 只 (+{stats["bars"]} 根), '
          f'停牌/退市甄别 {stats["suspended"]} 只, 异常 {stats["err"]} 只, 耗时 {time.time()-t0:.0f}s', flush=True)


if __name__ == '__main__':
    main()
