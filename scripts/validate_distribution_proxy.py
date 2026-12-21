#!/usr/bin/env python3
"""日线「出货日」代理 vs 真实分时的假阳性/假阴性校验（Phase B）。

背景：`DistributionDayDetector` 是原文第十章「分时一票否决」的日线代理
（放量 ∧ [(长上影 ∧ 收盘低位) ∨ 假突破]）。日线代理分不清「盘中冲高回落」与
「尾盘一笔砸盘」——本脚本用分钟线做真值，量化这件事。

采样：
  - 事件组：窗口内被代理标记的 (code, date)，随机抽样
  - 对照组：窗口内**放量**（vol/MA20 > 1.5）但未被标记的 (code, date)，随机抽样
    （放量是检测器的前置条件，缩量日不可能被标记，不进入对照）

真值（m15，日线代理的原文现象）：
  - 冲高回落 = 最高价**首次**出现 ≤14:00、最高价较开盘 ≥0.5%（确实冲高）、
               (最高-收盘)/最高 ≥1%，且收盘位于当日振幅下 40%
  - 高开低走 = 最高价≈开盘（未冲高）、随后回落≥1%、收盘低位
  - 尾盘砸盘 = 最高价首次出现 ≥14:30 且 (最高-收盘)/最高 ≥1%
  - 冲高拉回 = 高点≤14:00、回落≥1%，但收盘回到振幅 40% 以上

主指标：以「冲高回落」为真值算事件组精确率/对照组漏报率；
辅助指标：把「尾盘砸盘」也算作真出货时的口径。

分钟数据：优先复用 `store/minute/m15`；缺日期的代码经 `POST /api/minute/{code}/fetch`
补齐（应用需在运行）。分钟线只覆盖最近 ~40 个交易日（腾讯 mkline 上限）。

用法：
  python3 scripts/validate_distribution_proxy.py \
      [--start YYYY-MM-DD --end YYYY-MM-DD] \
      --event-sample 120 --control-sample 120 --seed 42

输出：`~/.free-harness/outputs/minute-validation/<timestamp>/report.md` + `result.json`
"""

from __future__ import annotations

import argparse
import gzip
import json
import math
import os
import random
import sqlite3
import sys
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from datetime import datetime, date, timedelta
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from harness_layout import data_root, market_db, outputs_dir  # noqa: E402
import analytics_read  # noqa: E402

UPPER_SHADOW_RATIO = 0.60   # DistributionDayDetector.UPPER_SHADOW_RATIO
CLOSE_LOW_RATIO = 0.30      # DistributionDayDetector.CLOSE_LOW_RATIO
VOLUME_RATIO = 1.50         # DistributionDayDetector.VOLUME_RATIO
BREAKOUT_LOOKBACK = 60      # DistributionDayDetector.BREAKOUT_LOOKBACK

MINUTE_PERIOD = "m15"
MIN_BARS_INTRADAY = 8       # 少于 8 根（2 小时）视为半日/停牌，不判形态


# ── 数据加载 ────────────────────────────────────────────────────────

def load_daily(conn: sqlite3.Connection, start: date, end: date):
    """按代码返回窗口前 150 天到窗口末的日线（SQLite 回退路径；保证 60 日回看 + 20 日均量）。"""
    since = (start - timedelta(days=150)).isoformat()
    rows = conn.execute(
        "select code, trade_date, open, high, low, close, volume "
        "from kline_daily where trade_date between ? and ? order by code, trade_date",
        (since, end.isoformat()),
    ).fetchall()
    by = defaultdict(list)
    for r in rows:
        by[r[0]].append(r)
    return by


def load_daily_any(start: date, end: date):
    """优先分析层 Parquet，失败回退 SQLite；返回 code -> bars 列表。"""
    since = start - timedelta(days=150)
    pq = analytics_read.daily_rows(since, end)
    if pq is not None:
        by = defaultdict(list)
        for r in pq:
            by[r[0]].append(r)
        print("[load] parquet kline_daily", file=sys.stderr)
        return by
    db = market_db()
    print(f"[load] sqlite {db}", file=sys.stderr)
    conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
    try:
        return load_daily(conn, start, end)
    finally:
        conn.close()


def minute_root() -> Path:
    """与 Java `MinuteStore.fromEnvironment()` 对齐：`<dataRoot>/store/minute`。"""
    return data_root() / "store" / "minute" / MINUTE_PERIOD


def read_minute(root: Path, code: str, day: str):
    p = root / code / f"{day}.jsonl.gz"
    if not p.is_file():
        return None
    try:
        with gzip.open(p, "rt", encoding="utf-8") as f:
            return [json.loads(line) for line in f if line.strip()]
    except Exception as e:  # noqa: BLE001
        print(f"[minute] 读取失败 {p}: {e}", file=sys.stderr)
        return None


# ── 日线代理（与 DistributionDayDetector 同口径） ──────────────────

def proxy_verdict(bars, i: int):
    """bars[i] 是否被日线代理标记；返回 (flag, detail)。"""
    o, h, l, c, v = (float(bars[i][2]), float(bars[i][3]), float(bars[i][4]),
                     float(bars[i][5]), float(bars[i][6]))
    rng = h - l
    if rng <= 0 or v <= 0:
        return False, {}
    vols = [float(b[6]) for b in bars[max(0, i - 20):i]]
    avg = sum(vols) / len(vols) if vols else 0
    if avg <= 0:
        return False, {}
    vr = v / avg
    if vr <= VOLUME_RATIO:
        return False, {"vr": round(vr, 3)}
    upper = (h - max(o, c)) / rng
    pos = (c - l) / rng
    prior_high = max(float(b[3]) for b in bars[max(0, i - BREAKOUT_LOOKBACK):i])
    breakout = h > prior_high and c < prior_high
    shadow = upper > UPPER_SHADOW_RATIO and pos < CLOSE_LOW_RATIO
    return (shadow or breakout), {
        "vr": round(vr, 3), "upper": round(upper, 3), "pos": round(pos, 3),
        "breakout": breakout, "shadow": shadow,
    }


# ── 分时真值 ────────────────────────────────────────────────────────

def intraday_shape(bars):
    """从 m15 分钟线提取当日形态；bars 需按时间升序。"""
    if not bars or len(bars) < MIN_BARS_INTRADAY:
        return None
    high = max(float(b["h"]) for b in bars)
    low = min(float(b["l"]) for b in bars)
    open_ = float(bars[0]["o"])
    close = float(bars[-1]["c"])
    # 首次见高（同日后面再创新高不算早盘冲高）
    hi_bar = next(b for b in bars if float(b["h"]) == high)
    hi_time = hi_bar["t"]
    rng = high - low
    pos = (close - low) / rng if rng > 0 else 0.0
    drop = (high - close) / high * 100 if high > 0 else 0.0
    spike = high >= open_ * 1.005
    early = hi_time <= "14:00"
    late = hi_time >= "14:30"
    if early and spike and drop >= 1.0 and pos < 0.40:
        shape = "冲高回落"
    elif early and not spike and drop >= 1.0 and pos < 0.40:
        shape = "高开低走"
    elif late and drop >= 1.0:
        shape = "尾盘砸盘"
    elif early and drop >= 1.0:
        shape = "冲高拉回"
    else:
        shape = "其他"
    return {
        "shape": shape, "hiTime": hi_time, "high": high, "low": low,
        "open": open_, "close": close, "spike": spike,
        "dropPct": round(drop, 2), "closePos": round(pos, 3),
    }


# ── 分钟数据补齐 ────────────────────────────────────────────────────

def http_port():
    for p in (data_root() / "runtime" / "http.port",
              Path(os.environ.get("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}"))
              / "free-harness" / "http.port"):
        if p.is_file():
            try:
                return int(p.read_text().strip())
            except Exception:  # noqa: BLE001
                continue
    return None


def post_fetch(base: str, code: str):
    url = f"{base}/api/minute/{code}/fetch?period={MINUTE_PERIOD}&count=640"
    req = urllib.request.Request(url, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=40) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            body = json.loads(e.read().decode("utf-8"))
        except Exception:  # noqa: BLE001
            body = {"error": f"HTTP {e.code}"}
        return body
    except Exception as e:  # noqa: BLE001
        return {"error": str(e)}


def ensure_minute(root: Path, codes_dates: dict, fetch: bool, base: str | None):
    """按代码补齐缺失日期；返回 (已覆盖, 失败列表, 抓取数)。"""
    missing_by_code = {}
    for code, days in codes_dates.items():
        missing = [d for d in days if not (root / code / f"{d}.jsonl.gz").is_file()]
        if missing:
            missing_by_code[code] = missing
    fetched, failed = 0, []
    if not missing_by_code:
        return True, failed, 0
    if not fetch or not base:
        return False, failed, 0
    codes = sorted(missing_by_code)
    print(f"[fetch] 需补齐 {len(codes)} 只代码的分钟线（缺 {sum(len(v) for v in missing_by_code.values())} 个日文件）",
          file=sys.stderr)
    for idx, code in enumerate(codes, 1):
        r = post_fetch(base, code)
        if r.get("bars", 0) > 0:
            fetched += 1
        else:
            failed.append({"code": code, "result": r})
        if idx % 20 == 0 or idx == len(codes):
            print(f"[fetch] {idx}/{len(codes)} 已补 {fetched} 只，失败 {len(failed)} 只",
                  file=sys.stderr)
        time.sleep(0.2)  # 应用侧还有 TencentRateLimiter；这里只防瞬时突发
    return True, failed, fetched


# ── 统计 ────────────────────────────────────────────────────────────

def pct(n, d):
    return round(n / d * 100, 1) if d else None


def wilson(k, n, z=1.96):
    """95% Wilson 置信区间（小样本比正态近似稳）。"""
    if not n:
        return None
    p = k / n
    denom = 1 + z * z / n
    center = (p + z * z / (2 * n)) / denom
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    return [round((center - half) * 100, 1), round((center + half) * 100, 1)]


def analyze(events, controls, root: Path):
    ev_rows, ctl_rows = [], []
    skipped = Counter()
    for e in events:
        bars = read_minute(root, e["code"], e["day"])
        shape = intraday_shape(bars) if bars else None
        if shape is None:
            skipped["event:" + ("缺分钟线" if not bars else "分钟线不足")] += 1
            continue
        truth = shape["shape"] == "冲高回落"
        ev_rows.append({**e, **shape, "truth": truth})
    for c in controls:
        bars = read_minute(root, c["code"], c["day"])
        shape = intraday_shape(bars) if bars else None
        if shape is None:
            skipped["control:" + ("缺分钟线" if not bars else "分钟线不足")] += 1
            continue
        truth = shape["shape"] == "冲高回落"
        ctl_rows.append({**c, **shape, "truth": truth})
    return ev_rows, ctl_rows, dict(skipped)


def summarize(ev_rows, ctl_rows):
    tp = sum(1 for r in ev_rows if r["truth"])
    fp = len(ev_rows) - tp
    fn = sum(1 for r in ctl_rows if r["truth"])
    tn = len(ctl_rows) - fn
    by_branch = {}
    for branch in ("shadow", "breakout"):
        rows = [r for r in ev_rows if r["branch"] == branch]
        if rows:
            hit = sum(1 for r in rows if r["truth"])
            by_branch[branch] = {"n": len(rows), "precision": pct(hit, len(rows)),
                                 "ci95": wilson(hit, len(rows))}
    fp_shapes = Counter(r["shape"] for r in ev_rows if not r["truth"])
    ctl_shapes = Counter(r["shape"] for r in ctl_rows)
    inclusive_tp = sum(1 for r in ev_rows if r["shape"] in ("冲高回落", "尾盘砸盘"))
    inclusive_fn = sum(1 for r in ctl_rows if r["shape"] in ("冲高回落", "尾盘砸盘"))
    return {
        "event": {"n": len(ev_rows), "tp": tp, "fp": fp,
                  "precisionPct": pct(tp, len(ev_rows)),
                  "precisionCi95": wilson(tp, len(ev_rows)),
                  "byBranch": by_branch, "fpShapes": dict(fp_shapes)},
        "control": {"n": len(ctl_rows), "fn": fn, "tn": tn,
                    "missRatePct": pct(fn, len(ctl_rows)),
                    "missRateCi95": wilson(fn, len(ctl_rows)),
                    "shapes": dict(ctl_shapes)},
        "inclusiveTailDrop": {
            "eventPrecisionPct": pct(inclusive_tp, len(ev_rows)),
            "controlMissRatePct": pct(inclusive_fn, len(ctl_rows)),
        },
    }


# ── 报告 ────────────────────────────────────────────────────────────

def write_report(out_dir: Path, args, summary, ev_rows, ctl_rows, skipped, failed, fetched):
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "result.json").write_text(json.dumps({
        "args": vars(args), "summary": summary,
        "skipped": skipped, "fetchFailed": failed[:50], "fetchedCodes": fetched,
        "events": ev_rows, "controls": ctl_rows,
    }, ensure_ascii=False, indent=2), encoding="utf-8")

    e, c, b = summary["event"], summary["control"], summary["inclusiveTailDrop"]
    lines = [
        "# 日线「出货日」代理 vs 分时真值（Phase B）",
        "",
        f"- 窗口：{args.start} → {args.end}；分钟周期：{MINUTE_PERIOD}",
        f"- 抽样：事件组 {args.event_sample}、对照组 {args.control_sample}（seed={args.seed}）",
        f"- 可用样本：事件组 {e['n']}、对照组 {c['n']}",
        f"- 跳过：{skipped}；补齐代码 {fetched} 只（失败 {len(failed)} 只）",
        "",
        "## 主口径：真值 = 冲高回落（高点≤14:00、回落≥1%、收盘振幅下 40%）",
        "",
        "| 组 | 样本 | 命中/真阳性 | 精确率 |",
        "|---|---|---|---|",
        f"| 事件组（代理=是） | {e['n']} | {e['tp']} | {e['precisionPct']}%（95% CI {e['precisionCi95'][0]}–{e['precisionCi95'][1]}） |",
        "",
        "| 对照组（放量但代理=否） | 样本 | 漏报（分时真冲高回落） | 漏报率 |",
        "|---|---|---|---|",
        f"| 对照组 | {c['n']} | {c['fn']} | {c['missRatePct']}%（95% CI {c['missRateCi95'][0]}–{c['missRateCi95'][1]}） |",
        "",
        f"- 分支精确率：{e['byBranch']}",
        f"- 事件组误报形态：{e['fpShapes']}",
        "",
        "## 辅助口径：把「尾盘砸盘」也算真出货",
        "",
        f"- 事件组精确率：{b['eventPrecisionPct']}%",
        f"- 对照组漏报率：{b['controlMissRatePct']}%",
        "",
        "## 方法边界",
        "",
        "- 真值要求「最高价较开盘 ≥0.5%」：高开即最高、随后一路走低的日子记为「高开低走」，不算冲高回落。",
        "- 15 分钟分辨率：无法区分「开盘 5 分钟冲高」与「半小时内冲高」；尾盘只到 14:45/15:00 两档。",
        "- 腾讯 mkline 无历史分页：只能覆盖最近约 40 个交易日（m15 640 根），本窗口不代表 2025–2026 全年。",
        "- 对照组按「放量」筛选：检测器缩量日不会触发，故不估总体准确率，只估「放量日里的漏报」。",
        "- 事件组与对照组均随机抽样；单日多次事件的代码按事件计，不按代码去重。",
    ]
    (out_dir / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return out_dir


# ── 入口 ────────────────────────────────────────────────────────────

def main():
    ap = argparse.ArgumentParser(description="日线出货日代理的分时校验")
    _today = date.today()
    ap.add_argument("--start", default=(_today - __import__("datetime").timedelta(days=60)).isoformat())
    ap.add_argument("--end", default=_today.isoformat())
    ap.add_argument("--event-sample", type=int, default=120)
    ap.add_argument("--control-sample", type=int, default=120)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--no-fetch", action="store_true", help="只用本地已有分钟线，不调 fetch")
    ap.add_argument("--out", default=None, help="输出目录（默认 outputs/minute-validation/<ts>）")
    args = ap.parse_args()

    start = date.fromisoformat(args.start)
    end = date.fromisoformat(args.end)
    by_code = load_daily_any(start, end)

    events, controls = [], []
    for code, bars in by_code.items():
        if len(bars) < 65:
            continue
        for i in range(60, len(bars)):
            day = bars[i][1]
            if not (start.isoformat() <= day <= end.isoformat()):
                continue
            flag, detail = proxy_verdict(bars, i)
            if not detail:
                continue
            if flag:
                branch = "shadow" if detail.get("shadow") else "breakout"
                events.append({"code": code, "day": day, "branch": branch, **detail})
            elif detail.get("vr", 0) > VOLUME_RATIO:
                controls.append({"code": code, "day": day, **detail})
    print(f"[sample] 事件池 {len(events)}，对照池（放量未标记）{len(controls)}", file=sys.stderr)

    rnd = random.Random(args.seed)
    ev_sample = rnd.sample(events, min(args.event_sample, len(events)))
    ctl_sample = rnd.sample(controls, min(args.control_sample, len(controls)))

    root = minute_root()
    codes_dates = defaultdict(set)
    for r in ev_sample + ctl_sample:
        codes_dates[r["code"]].add(r["day"])
    base = None if args.no_fetch else (f"http://127.0.0.1:{http_port()}" if http_port() else None)
    _, failed, fetched = ensure_minute(root, codes_dates, not args.no_fetch, base)

    ev_rows, ctl_rows, skipped = analyze(ev_sample, ctl_sample, root)
    summary = summarize(ev_rows, ctl_rows)

    stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    out_dir = Path(args.out) if args.out else outputs_dir() / "minute-validation" / stamp
    write_report(out_dir, args, summary, ev_rows, ctl_rows, skipped, failed, fetched)

    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"[report] {out_dir / 'report.md'}")


if __name__ == "__main__":
    main()
