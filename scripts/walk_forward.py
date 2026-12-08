#!/usr/bin/env python3
"""固定配置滚动 OOS 评测（批次 B）— 把回测区间切成连续窗口逐段跑。

**重要语义**：本脚本不拟合参数。每个窗口都是"用当前策略固定参数、在该区间独立回测"，
因此它是**滚动样本外评估**，不是 walk-forward 参数优化。参数搜索必须在外层另行完成，
否则同一窗口既调参又验证，结论无效。

用法：
  python3 scripts/walk_forward.py --strategy aigu --start 2024-01-01 --end 2025-12-31 \\
      --test-days 120 --step-days 120
  python3 scripts/walk_forward.py --start ... --end ... --print-windows  # 只打印切分

输出：每个窗口的收益/回撤/Sharpe/超额与 universeCoverage。只有窗口
非重叠、连续且全部成功时才输出跨窗复合收益；重叠/有缺口/有失败窗一律不输出，
避免把同一天行情重复计入期间收益。
需要应用已启动（读取 runtime/http.port；也可 --base-url）。
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from harness_layout import data_root, port_file_candidates  # noqa: E402


def discover_port() -> str:
    for p in port_file_candidates():
        try:
            port = p.read_text().strip()
            if port:
                return port
        except OSError:
            continue
    raise SystemExit("找不到 runtime/http.port——先启动应用，或用 --base-url")


def split_windows(start: date, end: date, test_days: int, step_days: int):
    if test_days <= 0 or step_days <= 0:
        raise SystemExit("--test-days/--step-days 必须为正")
    out = []
    cur = start
    while cur <= end:
        win_end = min(cur + timedelta(days=test_days - 1), end)
        out.append((cur, win_end))
        if win_end >= end:
            break
        cur = cur + timedelta(days=step_days)
    return out


def window_relation(windows):
    """窗口关系：contiguous/overlapping/gapped/empty（含端点，闭区间）。"""
    if not windows:
        return "empty"
    for (_, prev_end), (cur_start, _) in zip(windows, windows[1:]):
        if cur_start <= prev_end:
            return "overlapping"
        if cur_start > prev_end + timedelta(days=1):
            return "gapped"
    return "contiguous"


def compounded_window_return(windows, ok, relation):
    """仅非重叠连续完整窗口可连乘；否则返回 (None, 原因)。"""
    if relation == "overlapping":
        return None, "窗口重叠，连乘会重复计算共享交易日的行情"
    if relation == "gapped":
        return None, "窗口之间有缺口，连乘不是该区间的连续收益"
    if relation == "empty":
        return None, "无窗口"
    if len(ok) != len(windows):
        return None, "存在失败窗口，无法构成完整区间"
    acc = 1.0
    for r in ok:
        v = r["metrics"].get("totalReturn")
        if not isinstance(v, (int, float)):
            return None, "存在缺失 totalReturn 的窗口"
        acc *= (1.0 + float(v))
    return round(acc - 1.0, 4), "窗口连续且全部成功；按逐窗全额再投资连乘"


def post_backtest(base: str, strategy: str, start: date, end: date,
                  capital: float, warmup: int, timeout: float) -> dict:
    from urllib.parse import urlencode
    q = urlencode({
        "strategy": strategy,
        "start": start.isoformat(),
        "end": end.isoformat(),
        "capital": capital,
        "warmupDays": warmup,
    })
    req = urllib.request.Request(f"{base}/api/backtest/run?{q}", method="POST",
                                 data=b"{}", headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def run_window(base: str, strategy: str, start: date, end: date, capital: float,
               warmup: int, timeout: float, retry_409: int = 1800) -> dict:
    t0 = time.time()
    while True:
        try:
            body = post_backtest(base, strategy, start, end, capital, warmup, timeout)
            return {"status": "ok", "result": body, "elapsedSec": round(time.time() - t0, 1)}
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", "replace")
            if e.code == 409 and time.time() - t0 < retry_409:
                time.sleep(15)
                continue
            return {"status": "error", "http": e.code, "error": detail,
                    "elapsedSec": round(time.time() - t0, 1)}
        except Exception as e:  # noqa: BLE001 - 单窗失败不毁整轮
            return {"status": "error", "error": str(e),
                    "elapsedSec": round(time.time() - t0, 1)}


def metrics_of(result: dict) -> dict:
    m = (result or {}).get("metrics") or {}
    return {
        "totalReturn": m.get("totalReturn"),
        "annualizedReturn": m.get("annualizedReturn"),
        "benchmarkReturn": m.get("benchmarkReturn"),
        "alpha": m.get("alpha"),
        "maxDrawdown": m.get("maxDrawdown"),
        "sharpe": m.get("sharpe"),
        "totalTrades": m.get("totalTrades"),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--strategy", default="aigu")
    ap.add_argument("--start", required=True)
    ap.add_argument("--end", default=None, help="默认今天（CN）")
    ap.add_argument("--test-days", type=int, default=120, help="每个测试窗的日历天数")
    ap.add_argument("--step-days", type=int, default=None, help="默认等于 --test-days")
    ap.add_argument("--capital", type=float, default=1_000_000)
    ap.add_argument("--warmup-days", type=int, default=0)
    ap.add_argument("--base-url", default=None)
    ap.add_argument("--timeout", type=float, default=3600)
    ap.add_argument("--out", default=None)
    ap.add_argument("--print-windows", action="store_true", help="只打印切分，不联网")
    args = ap.parse_args()

    start = date.fromisoformat(args.start)
    end = date.fromisoformat(args.end) if args.end else datetime.now(ZoneInfo("Asia/Shanghai")).date()
    step = args.step_days or args.test_days
    windows = split_windows(start, end, args.test_days, step)
    if args.print_windows:
        print(json.dumps([{"start": a.isoformat(), "end": b.isoformat()}
                          for a, b in windows], ensure_ascii=False, indent=2))
        return 0

    base = (args.base_url or f"http://127.0.0.1:{discover_port()}").rstrip("/")
    results = []
    for i, (a, b) in enumerate(windows, 1):
        print(f"[{i}/{len(windows)}] {args.strategy} {a} → {b}", file=sys.stderr)
        r = run_window(base, args.strategy, a, b, args.capital, args.warmup_days, args.timeout)
        row = {"index": i, "start": a.isoformat(), "end": b.isoformat(), **r}
        if r["status"] == "ok":
            body = r["result"]
            row["metrics"] = metrics_of(body)
            row["universeCoverage"] = body.get("universeCoverage")
        results.append(row)
        if r["status"] == "ok":
            m = row["metrics"]
            print(f"    return={m['totalReturn']} alpha={m['alpha']} "
                  f"dd={m['maxDrawdown']} trades={m['totalTrades']}")
        else:
            print(f"    FAILED: {r.get('error')}", file=sys.stderr)

    ok = [r for r in results if r["status"] == "ok"]
    relation = window_relation(windows)
    compounded, compounded_note = compounded_window_return(windows, ok, relation)
    if relation == "contiguous" and len(ok) == len(windows):
        # 首窗/末窗必须覆盖请求区间；切窗逻辑本身保证，这里防御异常输入。
        if windows and (windows[0][0] != start or windows[-1][1] != end):
            compounded = None
            compounded_note = "窗口未覆盖完整请求区间"
    summary = {
        "strategy": args.strategy,
        "config": {"start": start.isoformat(), "end": end.isoformat(),
                   "testDays": args.test_days, "stepDays": step,
                   "capital": args.capital, "warmupDays": args.warmup_days},
        "semantics": "fixed-config rolling OOS windows; no parameter fitting",
        "windows": len(windows),
        "ok": len(ok),
        "failed": len(windows) - len(ok),
        "windowRelation": relation,
        "compoundedReturnAcrossWindows": compounded,
        "compoundedReturnNote": compounded_note,
        "results": results,
    }
    text = json.dumps(summary, ensure_ascii=False, indent=2)
    out = Path(args.out) if args.out else (
        data_root() / "outputs" / f"walk_forward_{args.strategy}_{start}_{end}.json")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(text + "\n", encoding="utf-8")
    shown = compounded if compounded is not None else "N/A"
    print(f"✅ {len(ok)}/{len(windows)} windows; compounded={shown}"
          f" ({compounded_note}); -> {out}")
    return 0 if not summary["failed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
