#!/usr/bin/env python3
"""因子组合研究 — 用 FactorPanel 的横截面因子做 top-N 组合，不经过 AIGU 触发池。

因子方向来自 2022-2024 rank IC（理论方向，非逐窗拟合）：
  正：STABILITY / DIVIDEND / CASH_QUALITY / ACCUMULATION
  负：PB / PRICE52W / MOMENTUM / CHIP_PROFIT / PS / REVERSAL / PE
每个因子先做当日横截面 rank，再等权合成；top N 等权，次开入场，持有 5 个交易日。
仅研究，不接入策略插件。
"""
from __future__ import annotations

import argparse
import bisect
import gzip
import json
import math
import sqlite3
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from factor_ic_study import data_root, load_bars, panel_files, rankdata  # noqa: E402
from harness_layout import factor_panel_dir  # noqa: E402

POS = {"STABILITY", "DIVIDEND", "CASH_QUALITY", "ACCUMULATION"}
NEG = {"PB", "PRICE52W", "MOMENTUM", "CHIP_PROFIT", "PS", "REVERSAL", "PE"}
HOLD = 5
COST = 0.001  # 单边


def load_panel(day: date, path: Path):
    rows = []
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for line in f:
            try:
                r = json.loads(line)
            except Exception:
                continue
            if r.get("st") or r.get("bse") or not r.get("lq", True):
                continue
            fac = r.get("f") or {}
            if len(fac) < 4:
                continue
            rows.append((r["c"], fac))
    return rows


def load_industry() -> dict[str, str]:
    p = data_root() / "data" / "cache" / "stock_info.jsonl"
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


def composite(rows, neutral="none", ind_map=None):
    """返回 [(code, score)]；neutral=industry/size/both 时先组内 rank。"""
    if not rows:
        return []
    if neutral == "none":
        return composite_raw(rows)
    ind_map = ind_map or {}
    vals = {k: [] for k in POS | NEG}
    for code, f in rows:
        for k in vals:
            v = f.get(k)
            if isinstance(v, (int, float)) and math.isfinite(v):
                vals[k].append((code, v))
    size_bucket = {}
    if neutral in ("size", "both"):
        sv = sorted((f.get("ASSET_SCALE"), c) for c, f in rows
                    if isinstance(f.get("ASSET_SCALE"), (int, float)))
        size_bucket = {c: i * 5 // max(1, len(sv)) for i, (_, c) in enumerate(sv)}
    ranks = {}
    for k, pairs in vals.items():
        if len(pairs) < 20:
            continue
        groups = defaultdict(list)
        for code, v in pairs:
            if neutral == "industry":
                g = ind_map.get(code, "?")
            elif neutral == "size":
                g = size_bucket.get(code, -1)
            else:
                g = (ind_map.get(code, "?"), size_bucket.get(code, -1))
            groups[g].append((code, v))
        m = {}
        for gvals in groups.values():
            if len(gvals) < 10:
                continue
            r = rankdata([v for _, v in gvals])
            for (code, _), rv in zip(gvals, r):
                m[code] = rv / (len(gvals) + 1)
        ranks[k] = m
    out = []
    for code, f in rows:
        parts = []
        for k, m in ranks.items():
            x = m.get(code)
            if x is None:
                continue
            parts.append(x if k in POS else 1 - x)
        if len(parts) >= 4:
            out.append((code, sum(parts) / len(parts)))
    return out


def composite_raw(rows):
    """返回 [(code, score)]；每个因子 rank 到 0..1，负向因子取反。"""
    if not rows:
        return []
    values = {k: [] for k in POS | NEG}
    for _, f in rows:
        for k in values:
            v = f.get(k)
            if isinstance(v, (int, float)) and math.isfinite(v):
                values[k].append(v)
    ranks = {}
    for k, vals in values.items():
        if len(vals) < 20:
            continue
        r = rankdata(vals)
        # map value -> percentile；重复值取同 rank，用首个映射即可
        m = {}
        for v, rv in zip(vals, r):
            m.setdefault(v, rv / (len(vals) + 1))
        ranks[k] = m
    out = []
    for code, f in rows:
        parts = []
        for k, m in ranks.items():
            v = f.get(k)
            if v not in m:
                continue
            x = m[v]
            parts.append(x if k in POS else 1 - x)
        if len(parts) >= 4:
            out.append((code, sum(parts) / len(parts)))
    return out


def load_index(db: Path, code: str, start: date, end: date):
    con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    rows = con.execute(
        """SELECT trade_date, open, close FROM kline_index
           WHERE code=? AND trade_date BETWEEN ? AND ? ORDER BY trade_date""",
        (code, start.isoformat(), end.isoformat())).fetchall()
    con.close()
    if not rows:
        return None
    ds = [r[0] for r in rows]
    return ds, [r[1] for r in rows], [r[2] for r in rows]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--from", dest="start", default="2022-10-01")
    ap.add_argument("--to", dest="end", default="2024-12-31")
    ap.add_argument("--step", type=int, default=5)
    ap.add_argument("--top", type=int, nargs="+", default=[20, 50])
    ap.add_argument("--filter", choices=["none", "ma200"], default="none")
    ap.add_argument("--neutral", choices=["none", "industry", "size", "both"], default="none")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()
    start, end = date.fromisoformat(args.start), date.fromisoformat(args.end)
    root = factor_panel_dir()
    bars = load_bars(data_root() / "data" / "market.db", start, end)
    industry = load_industry()
    bench = load_index(data_root() / "data" / "market.db", "SH000906", start, end)
    if not bench:
        print("missing SH000906 index", file=sys.stderr)
        return 1
    files = panel_files(root, start, end)[::max(1, args.step)]
    print(f"panels={len(files)} codes={len(bars)}", file=sys.stderr)

    results = {}
    def ma200_ok(d: date) -> bool:
        if args.filter == "none":
            return True
        ds, _, closes = bench
        k = bisect.bisect_left(ds, d.isoformat())
        if k < 200:
            return False
        return closes[k] > sum(closes[k - 199:k + 1]) / 200

    for top_n in args.top:
        equity = 1.0
        periods = []
        i = 0
        while i < len(files):
            d, p = files[i]
            rows = load_panel(d, p)
            scored = composite(rows, args.neutral, industry)
            scored.sort(key=lambda x: -x[1])
            picked = [c for c, _ in scored[:top_n]]
            rets = []
            exit_date = None
            if not ma200_ok(d):
                # 市场过滤：空仓现金，持有期按基准交易日推进
                ds, _, _ = bench
                k = bisect.bisect_left(ds, d.isoformat())
                if k + 1 + HOLD < len(ds):
                    exit_date = date.fromisoformat(ds[k + 1 + HOLD])
                periods.append((d, exit_date, 0, 0.0))
            else:
                for code in picked:
                    rec = bars.get(code)
                    if not rec:
                        continue
                    ds, opens, closes = rec
                    k = bisect.bisect_left(ds, d.isoformat())
                    if k >= len(ds) or ds[k] != d.isoformat() or k + 1 + HOLD >= len(closes):
                        continue
                    entry = opens[k + 1]
                    exitp = closes[k + 1 + HOLD]
                    if entry <= 0 or exitp <= 0:
                        continue
                    rets.append(exitp / entry - 1 - 2 * COST)
                    exit_date = date.fromisoformat(ds[k + 1 + HOLD])
                if rets:
                    r = sum(rets) / len(rets)
                    equity *= (1 + r)
                    periods.append((d, exit_date, len(rets), r))
            # 非重叠：跳到 exit_date 之后的第一个 panel
            if exit_date is not None:
                while i < len(files) and files[i][0] <= exit_date:
                    i += 1
            else:
                i += 1
        if not periods:
            print(f"top{top_n}: no periods")
            continue
        total = equity - 1
        rets = [x[3] for x in periods]
        mean = sum(rets) / len(rets)
        sd = math.sqrt(sum((x - mean) ** 2 for x in rets) / len(rets)) if len(rets) > 1 else 0
        b_rets = []
        b_timed = []
        for d, ex, _, _ in periods:
            if not bench:
                continue
            ds, opens, closes = bench
            k = bisect.bisect_left(ds, d.isoformat())
            if k < 0 or k >= len(ds) or k + 1 + HOLD >= len(closes):
                continue
            e = opens[k + 1]
            x = closes[k + 1 + HOLD]
            if e > 0:
                r = x / e - 1
                b_rets.append(r)
                b_timed.append(r if ma200_ok(d) else 0.0)
        bench_total = math.prod(1 + x for x in b_rets) - 1 if b_rets else 0
        bench_timed = math.prod(1 + x for x in b_timed) - 1 if b_timed else 0
        years = max(0.1, (periods[-1][1] - periods[0][0]).days / 365.0)
        ann = (1 + total) ** (1 / years) - 1
        eq = 1.0
        peak = 1.0
        mdd = 0.0
        for x in rets:
            eq *= 1 + x
            peak = max(peak, eq)
            mdd = max(mdd, 1 - eq / peak)
        sharpe = mean / sd * math.sqrt(252 / HOLD) if sd > 0 else 0
        results[top_n] = dict(total=total, ann=ann, mdd=mdd, sharpe=sharpe,
                              periods=len(periods), avg_hold=HOLD, bench=bench_total,
                              bench_timed=bench_timed)
        print(f"top{top_n}: total={total*100:.2f}% ann={ann*100:.2f}% maxDD={mdd*100:.2f}% "
              f"Sharpe={sharpe:.2f} periods={len(periods)} bench={bench_total*100:.2f}% "
              f"bench_timed={bench_timed*100:.2f}%")
    if args.out:
        Path(args.out).write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
