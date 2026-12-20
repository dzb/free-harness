#!/usr/bin/env python3
"""因子贡献分层报告 — 按行业、规模和市场状态汇总 StockScore 的逐因子贡献。

用法:
  python3 scripts/factor_exposure_report.py --strategy value --date 2026-12-05
不估算收益；读取当日 scores_<strategy>.jsonl 与 FactorPanel 的 ASSET_SCALE
（净利润/EPS 估算股本 × 当日前复权收盘价，作为估算市值五分位）。
"""
from __future__ import annotations

import argparse
import gzip
import json
import math
import sqlite3
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from harness_layout import data_root, factor_panel_dir, market_db  # noqa: E402
import analytics_read  # noqa: E402


def latest_batch_dir() -> Path:
    link = data_root() / "outputs/batch/latest"
    return link.resolve() if link.exists() else link


def load_scores(path: Path) -> list[dict]:
    rows = []
    if not path.exists():
        return rows
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            rows.append(json.loads(line))
        except Exception:
            continue
    return rows


def load_panel_asset_scale(panel: Path, day: date, use_parquet: bool = False) -> dict[str, float]:
    if use_parquet:
        return analytics_read.panel_asset_scale(day) or {}
    f = panel / f"{day.isoformat()}.jsonl.gz"
    out = {}
    if not f.exists():
        return out
    with gzip.open(f, "rt", encoding="utf-8") as h:
        for line in h:
            try:
                r = json.loads(line)
                v = (r.get("f") or {}).get("ASSET_SCALE")
                if isinstance(v, (int, float)) and math.isfinite(v):
                    out[r.get("c")] = float(v)
            except Exception:
                continue
    return out


def market_regime(day: date) -> str:
    rows = analytics_read.index_closes("SH000906", day, 60)
    if rows is None:
        p = market_db()
        if not p.exists():
            return "UNKNOWN"
        try:
            con = sqlite3.connect(f"file:{p}?mode=ro", uri=True)
            rows = con.execute(
                "SELECT trade_date, close FROM kline_index WHERE code='SH000906'"
                " AND trade_date <= ? ORDER BY trade_date DESC LIMIT 60",
                (day.isoformat(),)).fetchall()
            con.close()
        except Exception:
            return "UNKNOWN"
    closes = [float(r[1]) for r in rows if r[1] is not None]
    if len(closes) < 60:
        return "UNKNOWN"
    latest = closes[0]
    ma60 = sum(closes) / len(closes)
    return "BULL" if latest >= ma60 else "BEAR"


def contribution(row: dict, strategy: str) -> dict[str, float]:
    c = (row.get("factorContributions") or {}).get(strategy) or {}
    return {k: float(v) for k, v in c.items()
            if isinstance(v, (int, float)) and math.isfinite(v)}


def summarize(rows: list[dict], strategy: str, group, label_missing: str) -> dict:
    groups = defaultdict(list)
    for row in rows:
        c = contribution(row, strategy)
        if not c:
            continue
        groups[group(row)].append(c)
    out = {}
    for key, items in groups.items():
        sums = defaultdict(float)
        counts = defaultdict(int)
        for c in items:
            for factor, v in c.items():
                sums[factor] += v
                counts[factor] += 1
        avg = {k: sums[k] / counts[k] for k in sums}
        top = sorted(avg.items(), key=lambda kv: (-abs(kv[1]), kv[0]))[:5]
        out[key] = {"count": len(items), "average": avg, "top": top}
    return out


def spearman(a: list[float], b: list[float]) -> float | None:
    if len(a) < 3 or len(a) != len(b):
        return None

    def ranks(v):
        order = sorted(range(len(v)), key=v.__getitem__)
        r = [0.0] * len(v)
        i = 0
        while i < len(order):
            j = i
            while j + 1 < len(order) and v[order[j + 1]] == v[order[i]]:
                j += 1
            rank = (i + j) / 2.0 + 1
            for k in range(i, j + 1):
                r[order[k]] = rank
            i = j + 1
        return r
    ra, rb = ranks(a), ranks(b)
    ma, mb = sum(ra) / len(ra), sum(rb) / len(rb)
    va = sum((x - ma) ** 2 for x in ra)
    vb = sum((x - mb) ** 2 for x in rb)
    if va <= 0 or vb <= 0:
        return None
    cov = sum((x - ma) * (y - mb) for x, y in zip(ra, rb))
    return cov / math.sqrt(va * vb)


def duplicate_exposure(rows: list[dict], strategy: str) -> dict:
    pairs = [("REV_GROWTH", "SECTOR_EARNINGS"),
             ("TRUE_PROFIT", "CASH_QUALITY"), ("TRUE_PROFIT", "ROE")]
    out = {}
    for left, right in pairs:
        xs, ys = [], []
        for row in rows:
            c = contribution(row, strategy)
            if left in c and right in c:
                xs.append(c[left])
                ys.append(c[right])
        out[f"{left}~{right}"] = {"samples": len(xs), "rankCorrelation": spearman(xs, ys)}
    return out


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--strategy", default="value")
    ap.add_argument("--date", default=None)
    ap.add_argument("--scores", default=None)
    ap.add_argument("--panel", default=None)
    ap.add_argument("--out", default=None)
    args = ap.parse_args()
    batch = latest_batch_dir()
    day = date.fromisoformat(args.date) if args.date else date.fromisoformat(batch.name)
    scores = Path(args.scores) if args.scores else batch / f"scores_{args.strategy}.jsonl"
    use_pq_panel = args.panel is None and analytics_read.factor_panel_available()
    panel = Path(args.panel) if args.panel else (
        analytics_read.analytics_root() / "factor_panel" if use_pq_panel else factor_panel_dir())
    rows = load_scores(scores)
    if not rows:
        print(f"no scores: {scores}", file=sys.stderr)
        return 1
    asset = load_panel_asset_scale(panel, day, use_pq_panel)
    with_contrib = [r for r in rows if contribution(r, args.strategy)]
    ranked = sorted(asset.items(), key=lambda kv: kv[1])
    unique_values = sorted({v for _, v in ranked})
    rank_of = {v: i for i, v in enumerate(unique_values)}
    size_bucket = {}
    for code, value in ranked:
        # 同值必须同桶；按唯一值排名保留原 O(n log n) 去重语义。
        size_bucket[code] = rank_of[value] * 5 // max(1, len(unique_values))
    regime = market_regime(day)

    report = {
        "date": day.isoformat(),
        "strategy": args.strategy,
        "scores": str(scores),
        "panel": str(panel),
        "stocks": len(rows),
        "withContributions": len(with_contrib),
        "marketRegime": regime,
        "byMarketState": summarize(with_contrib, args.strategy,
                                    lambda r: regime, "UNKNOWN"),
        "byIndustry": summarize(with_contrib, args.strategy,
                                lambda r: r.get("industry") or "UNKNOWN", "UNKNOWN"),
        "bySizeQuintile": summarize(with_contrib, args.strategy,
                                    lambda r: size_bucket.get(r.get("code"), -1), -1),
        "duplicateExposure": duplicate_exposure(with_contrib, args.strategy),
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.out:
        Path(args.out).write_text(json.dumps(report, ensure_ascii=False, indent=2),
                                  encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
