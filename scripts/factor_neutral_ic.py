#!/usr/bin/env python3
"""因子中性化 IC — 对比原始 / 行业内 / 市值分组内的 fwd20 rank IC。

用途：判断 IC 是否只是行业或小市值暴露。数据用 FactorPanel + stock_info.jsonl；
不跑组合，不接策略。
"""
from __future__ import annotations

import argparse
import bisect
import gzip
import json
import math
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from factor_ic_study import (bar_at, load_bars, load_industry_book, market_calendar,
                             panel_files, pearson, rankdata)  # noqa: E402
from harness_layout import cache_dir, factor_panel_dir, market_db  # noqa: E402


def load_industry() -> dict[str, str]:
    p = cache_dir() / "stock_info.jsonl"
    out = {}
    if not p.exists():
        return out
    with open(p, encoding="utf-8") as f:
        for line in f:
            try:
                r = json.loads(line)
            except Exception:
                continue
            if r.get("code") and r.get("industry"):
                out[r["code"]] = r["industry"]
    return out


def group_ic(xs, ys, groups, min_group=20):
    """组内 rank IC，按组样本量加权。"""
    buckets = defaultdict(list)
    for x, y, g in zip(xs, ys, groups):
        buckets[g].append((x, y))
    total, ics = 0, []
    for vals in buckets.values():
        if len(vals) < min_group:
            continue
        rx = rankdata([v[0] for v in vals])
        ry = rankdata([v[1] for v in vals])
        ic = pearson(rx, ry)
        if ic is not None:
            ics.append((len(vals), ic))
            total += len(vals)
    if not ics:
        return None
    return sum(n * ic for n, ic in ics) / total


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
    root = Path(args.panel_dir) if args.panel_dir else factor_panel_dir()
    db = market_db()
    bars = load_bars(db, start, date.fromordinal(end.toordinal() + 45))
    calendar = market_calendar(bars)
    industry = load_industry_book()
    print(f"db={db}\npanel={root}\ncodes={len(bars)} industry={len(industry.current)}", file=sys.stderr)
    files = panel_files(root, start, end)[::max(1, args.step)]
    print(f"panels={len(files)}", file=sys.stderr)

    per_date = defaultdict(list)
    for d, p in files:
        with gzip.open(p, "rt", encoding="utf-8") as f:
            for line in f:
                try:
                    r = json.loads(line)
                except Exception:
                    continue
                code = r.get("c")
                if r.get("st") or r.get("bse") or not r.get("lq", True):
                    continue
                rec = bars.get(code)
                if not rec:
                    continue
                fac = r.get("f") or {}
                ci = bisect.bisect_left(calendar, d.isoformat())
                if ci >= len(calendar) or calendar[ci] != d.isoformat() or ci + 1 + 20 >= len(calendar):
                    continue
                entry_bar = bar_at(rec, calendar[ci + 1])
                exit_bar = bar_at(rec, calendar[ci + 1 + 20])
                if entry_bar is None or exit_bar is None:
                    continue
                entry, exitp = entry_bar[0], exit_bar[1]
                if entry <= 0 or exitp <= 0:
                    continue
                per_date[d].append((code, fac, exitp / entry - 1))

    factors = sorted({k for rows in per_date.values() for _, f, _ in rows for k in f})
    result = []
    for fac in factors:
        raw, inds, sizes = [], [], []
        unknown_industry = 0
        for d, rows in per_date.items():
            ind_map = industry.map_at(d)
            xs, ys, sg = [], [], []
            ix, iy, ig = [], [], []
            size_vals = [(f.get("ASSET_SCALE"), code, f, y) for code, f, y in rows
                         if isinstance(f.get("ASSET_SCALE"), (int, float))]
            # 当日估算市值（净利润/EPS 估股本 × 收盘价）五分位
            size_vals.sort(key=lambda t: t[0])
            bucket = {t[1]: (i * 5 // max(1, len(size_vals))) for i, t in enumerate(size_vals)}
            for code, f, y in rows:
                v = f.get(fac)
                if not isinstance(v, (int, float)) or not math.isfinite(v):
                    continue
                xs.append(v)
                ys.append(y)
                sg.append(bucket.get(code, -1))
                ind = ind_map.get(code)
                if ind is None:
                    unknown_industry += 1
                else:
                    ix.append(v)
                    iy.append(y)
                    ig.append(ind)
            if len(xs) < args.min_n:
                continue
            raw.append(pearson(rankdata(xs), rankdata(ys)))
            # 行业未知不归入 "?" 组：没有行业资料时行业中性结果应为不可判定。
            a = group_ic(ix, iy, ig) if len(ix) >= args.min_n else None
            b = group_ic(xs, ys, sg) if len(xs) >= args.min_n else None
            if a is not None:
                inds.append(a)
            if b is not None:
                sizes.append(b)
        def stat(v):
            v = [x for x in v if x is not None]
            if not v:
                return (None, None, None)
            m = sum(v) / len(v)
            sd = math.sqrt(sum((x - m) ** 2 for x in v) / len(v)) if len(v) > 1 else 0
            return (m, m / sd if sd else None, sum(1 for x in v if x > 0) / len(v))
        result.append({"factor": fac, "raw": stat(raw), "industry": stat(inds),
                       "sizeProxy": stat(sizes),
                       "unknownIndustrySamples": unknown_industry})

    result.sort(key=lambda x: -(x["industry"][0] or -9))
    print(f"{'factor':24} {'raw':>9} {'ind':>9} {'estMarketCap':>15} {'indIR':>7} {'indHit':>7} {'n':>5}")
    for x in result:
        r, i, s = x["raw"], x["industry"], x["sizeProxy"]
        fmt = lambda t: "   -   " if t[0] is None else f"{t[0]:+.4f}"
        print(f"{x['factor']:24} {fmt(r):>9} {fmt(i):>9} {fmt(s):>9} "
              f"{(i[1] or 0):+7.2f} {(i[2] or 0)*100:6.1f}% {len(per_date):5d}")
    if args.out:
        Path(args.out).write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        Path(str(args.out) + ".meta.json").write_text(json.dumps({
            "script": "factor_neutral_ic", "db": str(db), "panel": str(root),
            "from": start.isoformat(), "to": end.isoformat(),
            "sizeColumn": "ASSET_SCALE (estimated market cap: netProfit/EPS shares × close)",
            "industryUnknown": "excluded from industry-neutral groups; count per factor",
            "industrySource": "market.db stock_industry_history by effective_date; JSONL/current cache fallback",
        }, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
