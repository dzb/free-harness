#!/usr/bin/env python3
"""CN 基准指数日线补数 — 新浪 → kline_index。

`IndexKLineCollector` 只走腾讯（2026-10-30 被 WAF 拦死，HTTP 501），应用内补不动；
新浪 money 接口对指数仍可用。库内指数 volume 是**手**（新浪给股），重叠区探测量纲后写。

用法：python3 backfill_cn_index_sina.py [TARGET_DATE]
"""
import json
import sqlite3
import sys
import time
import urllib.request

import os
import sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from harness_layout import market_db

DB = str(market_db())
UA = {'User-Agent': 'Mozilla/5.0', 'Referer': 'https://finance.sina.com.cn/'}
CODES = ['SH000001', 'SH000300', 'SH000905', 'SH000906', 'SZ399001']
TARGET_DATE = sys.argv[1] if len(sys.argv) > 1 else '2026-10-30'


def fetch(code, datalen=20, retries=3):
    url = ("https://money.finance.sina.com.cn/quotes_service/api/json_v2.php/"
           f"CN_MarketData.getKLineData?symbol={code.lower()}&scale=240&ma=no&datalen={datalen}")
    last = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=20) as r:
                return json.load(r)
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(3.0 * (attempt + 1))
    raise last


def main():
    conn = sqlite3.connect(DB, timeout=60)
    cur = conn.cursor()
    total = 0
    for code in CODES:
        cur.execute("SELECT MAX(trade_date) FROM kline_index WHERE code=?", (code,))
        db_max = cur.fetchone()[0]
        if db_max and db_max >= TARGET_DATE:
            print(f'{code}: 已最新 ({db_max})', flush=True)
            continue
        rows = fetch(code)
        if not rows:
            print(f'{code}: 新浪空返回', flush=True)
            continue
        cur.execute(
            "SELECT trade_date, open, high, low, close, volume FROM kline_index "
            "WHERE code=? ORDER BY trade_date DESC LIMIT 25", (code,))
        db = {r[0]: r[1:] for r in cur.fetchall()}
        sina = []
        for r in rows:
            d = str(r.get('day', ''))[:10]
            if len(d) != 10:
                continue
            sina.append((d, float(r['open']), float(r['high']), float(r['low']),
                         float(r['close']), float(r['volume'])))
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
            print(f'{code}: 重叠价/量纲不符 pbad={pbad}/{checked} — 跳过', flush=True)
            continue
        div = 100 if lot >= share else 1
        fresh = [x for x in sina if db_max is None or x[0] > db_max]
        cur.executemany(
            "INSERT OR REPLACE INTO kline_index"
            " (code, trade_date, open, high, low, close, volume) VALUES (?, ?, ?, ?, ?, ?, ?)",
            [(code, d, o, h, l, c, round(v / div)) for d, o, h, l, c, v in fresh])
        conn.commit()
        total += len(fresh)
        print(f'{code}: +{len(fresh)} bar (量纲/{div}, db_max={db_max})', flush=True)
        time.sleep(1.5)
    conn.close()
    print(f'指数补数完成: {total} bar', flush=True)


if __name__ == '__main__':
    main()
