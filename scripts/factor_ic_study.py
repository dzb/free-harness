#!/usr/bin/env python3
"""因子横截面 rank IC 研究 — 用已缓存的 FactorPanel + K 线算 fwd 5/10/20。

用法:
  python3 scripts/factor_ic_study.py --from 2022-10-01 --to 2024-12-31 --step 5

输出每个因子的 mean IC / ICIR / 胜率 / 覆盖；不跑组合回测，不改变策略。
面板来自 outputs/factor-panel/v1/lag90/r2（可用 --panel-dir 覆盖）。
"""
from __future__ import annotations

import argparse
import bisect
import gzip
import json
import math
import os
import sqlite3
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path


def data_root() -> Path:
    explicit = os.environ.get("HARNESS_DATA_DIR")
    if explicit:
        return Path(explicit)
    xdg = os.environ.get("XDG_DATA_HOME")
    base = Path(xdg) if xdg else Path.home() / ".local" / "share"
    return base / "free-harness"


def load_bars(db: Path, start: date, end: date):
    """code -> (dates, opens, closes) QFQ；用 raw × factor，缺因子则跳过该 bar。"""
    con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    rows = con.execute(
        """SELECT k.code, k.trade_date, k.open, k.close, f.factor
           FROM kline_daily k
           LEFT JOIN factor_daily f
             ON f.market = k.market AND f.code = k.code AND f.trade_date = k.trade_date
           WHERE k.market='CN' AND k.trade_date BETWEEN ? AND ?
           ORDER BY k.code, k.trade_date""",
        (start.isoformat(), end.isoformat())).fetchall()
    con.close()
    out = {}
    for code, d, op, cl, fac in rows:
        if op is None or cl is None or fac is None or fac <= 0:
            continue
        rec = out.setdefault(code, ([], [], []))
        rec[0].append(d)
        rec[1].append(op * fac)
        rec[2].append(cl * fac)
    return out


def panel_files(root: Path, start: date, end: date):
    out = []
    for p in sorted(root.glob("*.jsonl.gz")):
        try:
            d = date.fromisoformat(p.name[:10])
        except ValueError:
            continue
        if start <= d <= end:
            out.append((d, p))
    return out


def rankdata(v):
    order = sorted(range(len(v)), key=v.__getitem__)
    out = [0.0] * len(v)
    i = 0
    while i < len(order):
        j = i
        while j + 1 < len(order) and v[order[j + 1]] == v[order[i]]:
            j += 1
        r = (i + j) / 2.0 + 1.0
        for k in range(i, j + 1):
            out[order[k]] = r
        i = j + 1
    return out


def pearson(a, b):
    n = len(a)
    if n < 3:
        return None
    ma = sum(a) / n
    mb = sum(b) / n
    va = sum((x - ma) ** 2 for x in a)
    vb = sum((x - mb) ** 2 for x in b)
    if va <= 0 or vb <= 0:
        return None
    cov = sum((x - ma) * (y - mb) for x, y in zip(a, b))
    return cov / math.sqrt(va * vb)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--from", dest="start", default="2022-10-01")
    ap.add_argument("--to", dest="end", default="2024-12-31")
    ap.add_argument("--step", type=int, default=5)
    ap.add_argument("--min-n", type=int, default=100)
    ap.add_argument("--panel-dir", default=None)
    ap.add_argument("--out", default=None)
    args = ap.parse_args()
    start, end = date.fromisoformat(args.start), date.fromisoformat(args.end)
    root = Path(args.panel_dir) if args.panel_dir else (
        data_root() / "outputs" / "factor-panel" / "v1" / "lag90" / "r2")
    db = data_root() / "data" / "market.db"
    print(f"panel={root}\ndb={db}", file=sys.stderr)
    bars = load_bars(db, start, end)
    print(f"bars codes={len(bars)}", file=sys.stderr)

    files = panel_files(root, start, end)
    files = files[::max(1, args.step)]
    print(f"panels={len(files)} (step={args.step})", file=sys.stderr)

    # 每个 panel 日：code -> (factors, fwd5/10/20)
    per_date = defaultdict(list)
    for d, p in files:
        with gzip.open(p, "rt", encoding="utf-8") as f:
            for line in f:
                try:
                    row = json.loads(line)
                except Exception:
                    continue
                code = row.get("c")
                fac = row.get("f") or {}
                rec = bars.get(code)
                if not rec:
                    continue
                ds, opens, closes = rec
                i = bisect.bisect_left(ds, d.isoformat())
                if i >= len(ds) or ds[i] != d.isoformat() or i + 1 >= len(ds):
                    continue
                entry = opens[i + 1]
                if entry <= 0:
                    continue
                fw = []
                ok = True
                for h in (5, 10, 20):
                    j = i + 1 + h
                    if j >= len(closes) or closes[j] <= 0:
                        ok = False
                        break
                    fw.append(closes[j] / entry - 1.0)
                if not ok:
                    continue
                per_date[d].append((fac, fw))

    factors = sorted({k for vals in per_date.values() for f, _ in vals for k in f})
    print(f"factors={len(factors)} dates={len(per_date)}", file=sys.stderr)

    out = []
    for fac in factors:
        ics = {5: [], 10: [], 20: []}
        cov = []
        for d, vals in per_date.items():
            xs, ys = [], {5: [], 10: [], 20: []}
            for f, fw in vals:
                v = f.get(fac)
                if v is None or not isinstance(v, (int, float)) or not math.isfinite(v):
                    continue
                xs.append(v)
                for h, fv in zip((5, 10, 20), fw):
                    ys[h].append(fv)
            if len(xs) < args.min_n:
                continue
            cov.append(len(xs))
            rx = rankdata(xs)
            for h in (5, 10, 20):
                ic = pearson(rx, rankdata(ys[h]))
                if ic is not None:
                    ics[h].append(ic)
        def stat(v):
            if not v:
                return None, None, None
            mean = sum(v) / len(v)
            sd = math.sqrt(sum((x - mean) ** 2 for x in v) / len(v)) if len(v) > 1 else 0
            return mean, (mean / sd if sd > 0 else None), sum(1 for x in v if x > 0) / len(v)
        s5, s10, s20 = stat(ics[5]), stat(ics[10]), stat(ics[20])
        out.append({"factor": fac, "dates": len(ics[20]),
                    "coverage": round(sum(cov) / len(cov), 1) if cov else 0,
                    "ic5": s5, "ic10": s10, "ic20": s20})
    out.sort(key=lambda x: (x["ic20"][0] is None, -(x["ic20"][0] or -9)))
    print(f"{'factor':24} {'n':>4} {'cov':>7} {'IC5':>8} {'IC10':>8} {'IC20':>8} {'ICIR20':>8} {'hit20':>7}")
    for x in out:
        def p(t):
            return "   -   " if t[0] is None else f"{t[0]:+.4f}"
        print(f"{x['factor']:24} {x['dates']:4d} {x['coverage']:7.0f} {p(x['ic5']):>8} "
              f"{p(x['ic10']):>8} {p(x['ic20']):>8} "
              f"{('   -   ' if x['ic20'][1] is None else f'{x['ic20'][1]:+.2f}'):>8} "
              f"{('   -   ' if x['ic20'][2] is None else f'{x['ic20'][2]*100:5.1f}%'):>7}")
    if args.out:
        Path(args.out).write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
