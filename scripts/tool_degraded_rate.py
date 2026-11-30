#!/usr/bin/env python3
"""统计最近 N 小时各工具的降级率（数据源：harness-*.log 的 [tool-call] 行）。

用法:
  python3 scripts/tool_degraded_rate.py [--hours 24] [--dir ~/.free-harness/logs]
  HARNESS_DATA_DIR=/path python3 scripts/tool_degraded_rate.py --hours 6

口径:
  - 只统计带显式状态的调用（status=ok/degraded/failed）；legacy 单独列，不参与降级率。
  - 降级率 = degraded / (ok+degraded+failed)；失败率 = failed / 同上。
  - 支持轮转后的 *.log.gz。
"""
import argparse
import glob
import gzip
import os
import re
import sys
import unicodedata
from collections import defaultdict
from datetime import datetime, timedelta

TS_RE = re.compile(r"^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})")
CALL_RE = re.compile(
    r"\[tool-call\] (\S+) status=(ok|degraded|failed|legacy) elapsed=(\d+)ms")
EXPLICIT = ("ok", "degraded", "failed")


def default_log_dir() -> str:
    root = os.environ.get("HARNESS_DATA_DIR") or os.path.join(
        os.path.expanduser("~"), ".free-harness")
    return os.path.join(root, "logs")


def iter_lines(log_dir: str):
    paths = sorted(glob.glob(os.path.join(log_dir, "harness-*.log")))
    paths += sorted(glob.glob(os.path.join(log_dir, "*.log.gz")))
    for path in paths:
        opener = gzip.open if path.endswith(".gz") else open
        try:
            with opener(path, "rt", encoding="utf-8", errors="replace") as f:
                for line in f:
                    yield line
        except Exception as e:  # 单个文件坏掉不影响整体统计
            print(f"[warn] 跳过 {path}: {e}", file=sys.stderr)


def disp_width(s: str) -> int:
    return sum(2 if unicodedata.east_asian_width(ch) in ("W", "F") else 1 for ch in s)


def pad(s: str, width: int) -> str:
    return s + " " * max(0, width - disp_width(s))


def pct(num: float, den: int) -> str:
    return f"{num * 100.0 / den:.1f}%" if den else "-"


def main() -> int:
    ap = argparse.ArgumentParser(description="最近 N 小时各工具降级率")
    ap.add_argument("--hours", type=float, default=24.0, help="回看小时数（默认 24）")
    ap.add_argument("--dir", default=None, help="日志目录（默认 $HARNESS_DATA_DIR/logs）")
    args = ap.parse_args()

    log_dir = args.dir or default_log_dir()
    if not os.path.isdir(log_dir):
        print(f"日志目录不存在: {log_dir}", file=sys.stderr)
        return 1

    since = datetime.now() - timedelta(hours=args.hours)
    counts = defaultdict(lambda: defaultdict(int))

    for line in iter_lines(log_dir):
        m_ts = TS_RE.match(line)
        if not m_ts:
            continue
        try:
            ts = datetime.strptime(m_ts.group(1), "%Y-%m-%d %H:%M:%S.%f")
        except ValueError:
            continue
        if ts < since:
            continue
        m = CALL_RE.search(line)
        if not m:
            continue
        counts[m.group(1)][m.group(2)] += 1

    rows = []
    for tool, st in counts.items():
        explicit = sum(st[s] for s in EXPLICIT)
        if explicit == 0:
            continue
        rows.append((tool, explicit, st["degraded"], st["failed"], st["legacy"]))
    rows.sort(key=lambda r: (-(r[2] / r[1]), -r[1], r[0]))

    total_calls = sum(r[1] for r in rows)
    total_deg = sum(r[2] for r in rows)
    total_fail = sum(r[3] for r in rows)
    print(f"最近 {args.hours:g} 小时工具调用（日志目录: {log_dir}）")
    if not rows:
        print("  没有带显式状态的调用（只统计 status=ok/degraded/failed；legacy 不计入）")
        return 0
    print(f"  显式调用 {total_calls}，降级 {total_deg}（{pct(total_deg, total_calls)}），"
          f"失败 {total_fail}（{pct(total_fail, total_calls)}）\n")

    headers = ["工具", "显式调用", "降级", "失败", "降级率", "失败率", "legacy"]
    table = [headers] + [[r[0], str(r[1]), str(r[2]), str(r[3]),
                          pct(r[2], r[1]), pct(r[3], r[1]), str(r[4])] for r in rows]
    widths = [max(disp_width(row[i]) for row in table) for i in range(len(headers))]
    for idx, row in enumerate(table):
        print("  " + "  ".join(pad(cell, widths[i]) for i, cell in enumerate(row)))
        if idx == 0:
            print("  " + "  ".join("-" * w for w in widths))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
