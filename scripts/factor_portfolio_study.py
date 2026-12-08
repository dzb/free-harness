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
from factor_ic_study import (INDUSTRY_HISTORY_SOURCES, bar_at, load_bars, load_industry_book,
                             panel_files, rankdata, forward_exit_index)  # noqa: E402
from harness_layout import cache_dir, factor_panel_dir, market_db  # noqa: E402

POS = {"STABILITY", "DIVIDEND", "CASH_QUALITY", "ACCUMULATION"}
NEG = {"PB", "PRICE52W", "MOMENTUM", "CHIP_PROFIT", "PS", "REVERSAL", "PE"}
HOLD = 5
MA_WINDOW = 200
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
            ind = ind_map.get(code)
            if neutral == "industry":
                if ind is None:
                    continue          # 行业未知不归入 "?" 组
                g = ind
            elif neutral == "size":
                g = size_bucket.get(code, -1)
            else:
                if ind is None:
                    continue
                g = (ind, size_bucket.get(code, -1))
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


def load_index(db: Path, code: str, start: date, end: date, *, lookback: int = 0):
    con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    try:
        rows = con.execute(
            """WITH history AS (
                   SELECT trade_date, open, close FROM kline_index
                   WHERE code=? AND trade_date < ? ORDER BY trade_date DESC LIMIT ?
               )
               SELECT trade_date, open, close FROM history
               UNION ALL
               SELECT trade_date, open, close FROM kline_index
               WHERE code=? AND trade_date BETWEEN ? AND ? ORDER BY trade_date""",
            (code, start.isoformat(), lookback, code, start.isoformat(), end.isoformat())
        ).fetchall()
    finally:
        con.close()
    if not rows or rows[-1][0] < start.isoformat():
        return None
    return [r[0] for r in rows], [r[1] for r in rows], [r[2] for r in rows]


def valid_price(value):
    return isinstance(value, (int, float)) and math.isfinite(value) and value > 0


def benchmark_window(bench, signal_index, exit_index, market_filter):
    dates, opens, closes = bench
    entry_price, exit_price = opens[signal_index + 1], closes[exit_index]
    for day, price in ((dates[signal_index + 1], entry_price), (dates[exit_index], exit_price)):
        if not valid_price(price):
            raise ValueError(f"invalid benchmark price on {day}")
    invest = True
    if market_filter == "ma200":
        history = closes[max(0, signal_index - MA_WINDOW + 1):signal_index + 1]
        if len(history) < MA_WINDOW or not all(map(valid_price, history)):
            raise ValueError(f"MA200 requires {MA_WINDOW} valid closes through {dates[signal_index]}")
        invest = history[-1] > sum(history) / MA_WINDOW
    return exit_price / entry_price - 1, invest


def strategy_metrics(periods):
    rets = [period[3] for period in periods]
    if not rets or any(r is None for r in rets):
        return dict(total=None, ann=None, mdd=None, sharpe=None)
    equity = peak = 1.0
    mdd = 0.0
    for r in rets:
        equity *= 1 + r
        peak = max(peak, equity)
        mdd = max(mdd, 1 - equity / peak)
    years = max(0.1, (periods[-1][1] - periods[0][0]).days / 365.0)
    mean = sum(rets) / len(rets)
    sd = math.sqrt(sum((r - mean) ** 2 for r in rets) / len(rets))
    sharpe = mean / sd * math.sqrt(252 / HOLD) if sd > 0 else 0
    return dict(total=equity - 1, ann=equity ** (1 / years) - 1, mdd=mdd, sharpe=sharpe)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--from", dest="start", default="2022-10-01")
    ap.add_argument("--to", dest="end", default="2024-12-31")
    ap.add_argument("--step", type=int, default=5)
    ap.add_argument("--top", type=int, nargs="+", default=[20, 50])
    ap.add_argument("--filter", choices=["none", "ma200"], default="none")
    ap.add_argument("--neutral", choices=["none", "industry", "size", "both"], default="none")
    ap.add_argument("--allow-current-industry-fallback", action="store_true", help="仅敏感性分析；允许当前行业回退（有前视风险）")
    ap.add_argument("--panel-dir", default=None)
    ap.add_argument("--out", default=None)
    args = ap.parse_args()
    if any(n <= 0 for n in args.top):
        ap.error("--top values must be positive")
    start, end = date.fromisoformat(args.start), date.fromisoformat(args.end)
    root = Path(args.panel_dir) if args.panel_dir else factor_panel_dir()
    db = market_db()
    bars = load_bars(db, start, date.fromordinal(end.toordinal() + 45))
    industry = load_industry_book() if args.neutral in ("industry", "both") else None
    bench = load_index(db, "SH000906", start, date.fromordinal(end.toordinal() + 45),
                       lookback=MA_WINDOW - 1 if args.filter == "ma200" else 0)
    if not bench:
        print(f"missing SH000906 index in {db}", file=sys.stderr)
        return 1
    files = panel_files(root, start, end)[::max(1, args.step)]
    print(f"db={db}\npanel={root}\npanels={len(files)} codes={len(bars)}", file=sys.stderr)

    results = {}
    for top_n in args.top:
        periods = []
        b_rets = []
        b_timed = []
        incomplete_from = None
        unscoreable_dates = []
        cash_periods = unfilled_slots = missing_price_positions = 0
        i = 0
        while i < len(files):
            d, p = files[i]
            # 组合窗口由基准交易日历决定，不能取最后一只有效股票的退出日。
            dsb = bench[0]
            kb = bisect.bisect_left(dsb, d.isoformat())
            if kb >= len(dsb) or dsb[kb] != d.isoformat():
                print(f"missing SH000906 index on signal date {d}", file=sys.stderr)
                return 1
            exit_index = forward_exit_index(kb, HOLD)
            if exit_index >= len(dsb):
                incomplete_from = d.isoformat()
                print(f"top{top_n}: incomplete benchmark horizon from {d}; "
                      f"last available session {dsb[-1]}", file=sys.stderr)
                break
            try:
                bench_return, invest = benchmark_window(bench, kb, exit_index, args.filter)
            except ValueError as error:
                print(f"SH000906: {error}", file=sys.stderr)
                return 1
            exit_date = date.fromisoformat(dsb[exit_index])
            rows = load_panel(d, p)
            ind_map = industry.map_at(d, allow_current=args.allow_current_industry_fallback) if industry else {}
            scored = composite(rows, args.neutral, ind_map)
            scored.sort(key=lambda x: -x[1])
            picked = [c for c, _ in scored[:top_n]]
            weight = 1.0 / top_n
            ret_sum = 0.0
            valued = 0
            next_cash = (date.fromisoformat(dsb[exit_index + 1])
                         if exit_index + 1 < len(dsb) else None)
            if not invest:
                # 市场过滤：空仓现金，持有期仍按基准交易日推进
                cash_periods += 1
                periods.append((d, exit_date, 0, 0.0, None, 0.0, next_cash))
            elif not picked:
                unscoreable_dates.append({
                    "signalDate": d.isoformat(), "panelCandidates": len(rows),
                    "candidatesWithIndustry": sum(code in ind_map for code, _ in rows) if industry else None,
                })
                periods.append((d, exit_date, 0, None, None, 0.0, next_cash))
            else:
                entry_day = dsb[kb + 1]
                exit_day = dsb[exit_index]
                for code in picked:
                    rec = bars.get(code)
                    if not rec:
                        continue
                    # 所有股票使用同一基准交易日的入场/退出价；停牌缺价记未估值，
                    # 不再按各自的下标顺延退出日（R1/R3）。
                    entry_bar = bar_at(rec, entry_day)
                    exit_bar = bar_at(rec, exit_day)
                    if entry_bar is None or exit_bar is None:
                        continue
                    entry = entry_bar[0]
                    exitp = exit_bar[1]
                    if not valid_price(entry) or not valid_price(exitp):
                        continue
                    # 固定 1/top_n 权重；缺退出价的仓位保留权重、按 0 收益冻结，
                    # 不再把它的权重事后分给其他股票（R3）。
                    ret_sum += weight * (exitp / entry - 1 - 2 * COST)
                    valued += 1
                missing = len(picked) - valued
                missing_price_positions += missing
                unfilled_slots += top_n - len(picked)
                periods.append((d, exit_date, valued, ret_sum,
                                valued / top_n, missing * weight, next_cash))
            b_rets.append(bench_return)
            b_timed.append(bench_return if invest else 0.0)
            # 非重叠：跳到 exit_date 之后的第一个 panel
            while i < len(files) and files[i][0] <= exit_date:
                i += 1
        metrics = strategy_metrics(periods)
        min_coverage = min((x[4] for x in periods if x[4] is not None), default=None)
        unvalued_periods = sum(1 for x in periods if x[5] > 0)
        bench_total = math.prod(1 + x for x in b_rets) - 1 if b_rets else None
        bench_timed = math.prod(1 + x for x in b_timed) - 1 if b_timed else None
        if unscoreable_dates:
            status = "insufficient_scores"
            summary = f"unavailable (no scoreable candidates on {len(unscoreable_dates)} signal dates)"
        elif not periods:
            status = "incomplete_horizon" if incomplete_from else "no_panels"
            summary = f"no completed windows ({status})"
        else:
            status = "incomplete_tail" if incomplete_from else "ok"
            summary = ("total={total:.2%} ann={ann:.2%} maxDD={mdd:.2%} Sharpe={sharpe:.2f}"
                       .format(**metrics))
        results[top_n] = dict(**metrics, status=status,
                              unscoreableDates=unscoreable_dates, marketFilterCashPeriods=cash_periods,
                              unfilledSlots=unfilled_slots, missingPricePositions=missing_price_positions,
                              periods=len(periods), avg_hold=HOLD if periods else None, bench=bench_total,
                              bench_timed=bench_timed, incompleteHorizonFrom=incomplete_from,
                              minCoverage=min_coverage, unvaluedPeriods=unvalued_periods,
                              nextCashDate=(periods[-1][6].isoformat()
                                            if periods and periods[-1][6] else None),
                              benchmark="SH000906", weight="fixed 1/top_n",
                              db=str(db), panel=str(root))
        bench_text = "-" if bench_total is None else f"{bench_total:.2%}"
        timed_text = "-" if bench_timed is None else f"{bench_timed:.2%}"
        coverage = "-" if min_coverage is None else f"{min_coverage:.1%}"
        print(f"top{top_n}: {summary} periods={len(periods)} bench={bench_text} "
              f"bench_timed={timed_text} minCoverage={coverage} "
              f"unvaluedPeriods={unvalued_periods}")
    if args.out:
        Path(args.out).write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        Path(str(args.out) + ".meta.json").write_text(json.dumps({
            "script": "factor_portfolio_study", "db": str(db), "panel": str(root),
            "from": start.isoformat(), "to": end.isoformat(), "benchmark": "SH000906",
            "weights": "fixed 1/top_n; missing exit price freezes its weight at 0 return",
            "neutral": args.neutral, "filter": args.filter,
            "rebalance": "first sampled panel strictly after the previous exit; gaps remain in cash",
            "sharpe": "period-return Sharpe scaled by sqrt(252/5); excludes gaps between holding periods",
            "industrySource": INDUSTRY_HISTORY_SOURCES if industry else None,
            "currentIndustryFallback": bool(industry and args.allow_current_industry_fallback),
            "fallbackWarning": ("stock_info.jsonl current-cache fallback carries look-ahead risk"
                                if industry and args.allow_current_industry_fallback else None),
            "minCoverage": "minimum priced weight (fixed 1/top_n) among periods with selections",
            "unvaluedPeriods": "periods with a selection missing an entry or exit price",
        }, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
