#!/usr/bin/env python3
"""因子横截面 rank IC 研究 — 用已缓存的 FactorPanel + K 线算 fwd 5/10/20。

用法:
  python3 scripts/factor_ic_study.py --from 2022-10-01 --to 2024-12-31 --step 5

输出每个因子的 mean IC / ICIR / 胜率 / 覆盖；不跑组合回测，不改变策略。
面板来自 outputs/factor-panel/<最新版本>/lag90/<revision>（可用 --panel-dir 覆盖）。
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
from harness_layout import cache_dir, factor_panel_dir, market_db  # noqa: E402
import analytics_read  # noqa: E402


def load_bars(db: Path, start: date, end: date):
    """code -> (dates, opens, closes) QFQ；优先分析层 Parquet，否则 SQLite。"""
    pq = analytics_read.load_bars(start, end)
    if pq is not None:
        return pq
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


def resolve_panel(panel_dir_arg, start: date, end: date):
    """返回 (panel_label_root, files, use_parquet)。显式 --panel-dir 始终读 gz 目录。"""
    if panel_dir_arg is None and analytics_read.factor_panel_available():
        root = analytics_read.analytics_root() / "factor_panel"
        return root, [(d, None) for d in analytics_read.panel_dates(start, end)], True
    root = Path(panel_dir_arg) if panel_dir_arg else factor_panel_dir()
    return root, panel_files(root, start, end), False


def iter_panel_rows(day: date, path, use_parquet: bool):
    if use_parquet:
        for r in (analytics_read.panel_rows(day) or []):
            yield r
        return
    with gzip.open(path, "rt", encoding="utf-8") as f:
        for line in f:
            try:
                yield json.loads(line)
            except Exception:
                continue


def market_calendar(bars):
    """全市场交易日并集；未来标签按这个日历推进，停牌股缺价记为缺失而不是顺延下标。"""
    days = set()
    for ds, _, _ in bars.values():
        days.update(ds)
    return sorted(days)


def forward_exit_index(signal_index: int, holding_days: int) -> int:
    """Exit at the close of the Hth session after next-session-open entry."""
    if holding_days <= 0:
        raise ValueError("holding_days must be positive")
    return signal_index + holding_days


def bar_at(rec, day):
    """返回该股票在指定交易日的 (open, close)；当日无 bar 返回 None。"""
    ds, opens, closes = rec
    i = bisect.bisect_left(ds, day)
    if i >= len(ds) or ds[i] != day:
        return None
    return opens[i], closes[i]


INDUSTRY_HISTORY_SOURCES = ("analytics/v1 stock_industry_history Parquet (effective_date), "
                            "market.db stock_industry_history and "
                            "stock_info_history.jsonl (effectiveFrom), where available")


def load_current_industry_map():
    """当前行业归属：Parquet stock_enrichment 优先，其次 market.db，旧 JSONL 回退。"""
    pq = analytics_read.current_industry_map()
    if pq is not None:
        return pq
    current = {}
    db = market_db()
    if db.exists():
        try:
            con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
            try:
                for code, industry in con.execute(
                        "SELECT code, industry FROM stock_enrichment WHERE market='CN'"
                ).fetchall():
                    if code and industry:
                        current[code] = industry
            finally:
                con.close()
        except Exception:
            pass
    cache = cache_dir()
    cur_file = cache / "stock_info.jsonl"
    if cur_file.exists():
        for line in cur_file.read_text(encoding="utf-8").splitlines():
            try:
                r = json.loads(line)
            except Exception:
                continue
            if r.get("code") and r.get("industry") and r["code"] not in current:
                current[r["code"]] = r["industry"]
    return current


def load_industry_book():
    """合并有生效日期的行业记录；分析层 Parquet 优先，否则 SQLite/JSONL。"""
    current = load_current_industry_map()
    pq_hist = analytics_read.industry_history()
    if pq_hist is not None:
        return IndustryBook(current, defaultdict(list, pq_hist))
    history = defaultdict(set)
    db = market_db()
    if db.exists():
        try:
            con = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
            for code, industry, d in con.execute(
                    "SELECT code, industry, effective_date FROM stock_industry_history"
                    " WHERE market='CN'").fetchall():
                try:
                    history[code].add((date.fromisoformat(str(d)[:10]), industry))
                except Exception:
                    continue
            con.close()
        except Exception:
            pass
    cache = cache_dir()
    hist_file = cache / "stock_info_history.jsonl"
    if hist_file.exists():
        for line in hist_file.read_text(encoding="utf-8").splitlines():
            try:
                r = json.loads(line)
                d = date.fromisoformat(str(r.get("effectiveFrom", ""))[:10])
            except Exception:
                continue
            if r.get("code") and r.get("industry"):
                history[r["code"]].add((d, r["industry"]))
    out = defaultdict(list)
    for code, vals in history.items():
        out[code] = sorted(vals)
    return IndustryBook(current, out)


class IndustryBook:
    def __init__(self, current, history):
        self.current = current
        self.history = history

    def at(self, code, day, allow_current=False):
        vals = self.history.get(code)
        if vals:
            chosen = None
            for d, industry in vals:
                if d <= day:
                    chosen = industry
                else:
                    break
            if chosen is not None:
                return chosen
        return self.current.get(code) if allow_current else None

    def map_at(self, day, allow_current=False):
        codes = set(self.current) | set(self.history)
        return {code: ind for code in codes
                if (ind := self.at(code, day, allow_current=allow_current)) is not None}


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
    root, all_files, use_parquet = resolve_panel(args.panel_dir, start, end)
    db = market_db()
    print(f"panel={root} ({'parquet' if use_parquet else 'gz'})\ndb={db}", file=sys.stderr)
    # 未来标签需要超过面板末日 20 个交易日；单独加载到 end+45 天，避免尾端样本被截掉。
    bars = load_bars(db, start, date.fromordinal(end.toordinal() + 45))
    calendar = market_calendar(bars)
    print(f"bars codes={len(bars)} calendar={len(calendar)}", file=sys.stderr)

    files = all_files[::max(1, args.step)]
    print(f"panels={len(files)} (step={args.step})", file=sys.stderr)

    # 每个 panel 日：code -> (factors, fwd5/10/20)
    per_date = defaultdict(list)
    eligible = defaultdict(int)
    pooled = defaultdict(int)
    for d, p in files:
        for row in iter_panel_rows(d, p, use_parquet):
                code = row.get("c")
                # 与组合研究同股票池：ST/北交所/非流动不进入 IC 样本。
                pooled["rows"] += 1
                if row.get("st"):
                    pooled["st"] += 1
                    continue
                if row.get("bse"):
                    pooled["bse"] += 1
                    continue
                if not row.get("lq", True):
                    pooled["illiquid"] += 1
                    continue
                fac = row.get("f") or {}
                rec = bars.get(code)
                if not rec:
                    pooled["noBars"] += 1
                    continue
                ci = bisect.bisect_left(calendar, d.isoformat())
                if ci >= len(calendar) or calendar[ci] != d.isoformat():
                    continue
                entry_day = calendar[ci + 1] if ci + 1 < len(calendar) else None
                if entry_day is None:
                    continue
                entry_bar = bar_at(rec, entry_day)
                if entry_bar is None or entry_bar[0] <= 0:
                    continue
                eligible[d] += 1
                entry = entry_bar[0]
                fw = {}
                for h in (5, 10, 20):
                    j = forward_exit_index(ci, h)
                    exit_day = calendar[j] if j < len(calendar) else None
                    exit_bar = bar_at(rec, exit_day) if exit_day else None
                    fw[h] = (exit_bar[1] / entry - 1.0
                             if exit_bar is not None and exit_bar[1] > 0 else None)
                per_date[d].append((fac, fw))

    factors = sorted({k for vals in per_date.values() for f, _ in vals for k in f})
    print(f"factors={len(factors)} dates={len(per_date)} pool={dict(pooled)}", file=sys.stderr)

    out = []
    for fac in factors:
        ics = {5: [], 10: [], 20: []}
        cov = {5: [], 10: [], 20: []}
        cov_ratio = {5: [], 10: [], 20: []}
        end_dates = {5: None, 10: None, 20: None}
        for d, vals in per_date.items():
            xs = {5: [], 10: [], 20: []}
            ys = {5: [], 10: [], 20: []}
            for f, fw in vals:
                v = f.get(fac)
                if v is None or not isinstance(v, (int, float)) or not math.isfinite(v):
                    continue
                for h in (5, 10, 20):
                    fv = fw.get(h)
                    if fv is None:
                        continue            # 每个未来周期独立，20 日缺价不拖累 5/10 日
                    xs[h].append(v)
                    ys[h].append(fv)
            for h in (5, 10, 20):
                if len(xs[h]) < args.min_n:
                    continue
                rx = rankdata(xs[h])
                ic = pearson(rx, rankdata(ys[h]))
                if ic is not None:
                    ics[h].append(ic)
                    cov[h].append(len(xs[h]))
                    if eligible.get(d, 0) > 0:
                        cov_ratio[h].append(len(xs[h]) / eligible[d])
                    end_dates[h] = d
        def stat(v):
            if not v:
                return None, None, None
            mean = sum(v) / len(v)
            sd = math.sqrt(sum((x - mean) ** 2 for x in v) / len(v)) if len(v) > 1 else 0
            return mean, (mean / sd if sd > 0 else None), sum(1 for x in v if x > 0) / len(v)
        row = {"factor": fac}
        for h in (5, 10, 20):
            row[f"ic{h}"] = stat(ics[h])
            row[f"dates{h}"] = len(ics[h])
            row[f"coverage{h}"] = round(sum(cov[h]) / len(cov[h]), 1) if cov[h] else 0
            row[f"coverageRatio{h}"] = (round(sum(cov_ratio[h]) / len(cov_ratio[h]), 4)
                                        if cov_ratio[h] else 0)
            row[f"end{h}"] = end_dates[h].isoformat() if end_dates[h] else None
        row["dates"] = row["dates20"]
        row["coverage"] = row["coverage20"]
        out.append(row)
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
        Path(str(args.out) + ".meta.json").write_text(json.dumps({
            "script": "factor_ic_study", "db": str(db), "panel": str(root),
            "panelBackend": "parquet" if use_parquet else "gz",
            "from": start.isoformat(), "to": end.isoformat(),
            "horizons": [5, 10, 20], "stockPool": "exclude ST/BSE/illiquid",
            "poolCounts": dict(pooled),
        }, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
