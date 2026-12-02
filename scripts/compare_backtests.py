#!/usr/bin/env python3
"""对比两份 /api/backtest/run 结果 — 重构/参数改动的订单级回归。

用法:
  python3 scripts/compare_backtests.py old.json new.json [--tol 1e-9]

比较 metrics、逐日 orders、逐日 positions、strategyId/config；差异返回 1。
只读本地 JSON，不连服务。
"""
from __future__ import annotations

import argparse
import json
import math
import sys


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def close(a, b, tol):
    if isinstance(a, (int, float)) and isinstance(b, (int, float)):
        return math.isclose(float(a), float(b), rel_tol=tol, abs_tol=tol)
    return a == b


def diff(a, b, path, tol, out):
    if isinstance(a, dict) and isinstance(b, dict):
        for k in sorted(set(a) | set(b)):
            if k not in a or k not in b:
                out.append(f"{path}.{k}: missing on one side")
            else:
                diff(a[k], b[k], f"{path}.{k}", tol, out)
    elif isinstance(a, list) and isinstance(b, list):
        if len(a) != len(b):
            out.append(f"{path}: length {len(a)} != {len(b)}")
        for i, (x, y) in enumerate(zip(a, b)):
            diff(x, y, f"{path}[{i}]", tol, out)
    elif not close(a, b, tol):
        out.append(f"{path}: {a!r} != {b!r}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("old")
    ap.add_argument("new")
    ap.add_argument("--tol", type=float, default=1e-9)
    ap.add_argument("--max-report", type=int, default=20)
    args = ap.parse_args()

    old, new = load(args.old), load(args.new)
    out = []
    for key in ("strategyId", "config", "metrics", "records"):
        if key not in old or key not in new:
            out.append(f"{key}: missing")
        else:
            diff(old[key], new[key], key, args.tol, out)
    if out:
        print(f"❌ {len(out)} difference(s)", file=sys.stderr)
        for line in out[:args.max_report]:
            print("  " + line, file=sys.stderr)
        if len(out) > args.max_report:
            print(f"  ... {len(out) - args.max_report} more", file=sys.stderr)
        return 1
    print("✅ backtest outputs identical (metrics/orders/positions/config)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
