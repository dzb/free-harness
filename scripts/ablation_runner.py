#!/usr/bin/env python3
"""aigu policy 消融 runner — 每个变体独立重启应用，跑同一窗口并保存 JSON。

用法:
  python3 scripts/ablation_runner.py --start 2022-10-01 --end 2024-12-31 \
      --variants variants.json --out-dir runtime/ablation/2026-12-03

variants.json: [{"name":"baseline","props":{}}, {"name":"hold8","props":{"aigu.holdCount":"8"}}]

设计约束:
- 不拟合参数；只是把显式变体跑在同一条时间线上，结果供后续 walk-forward/前瞻验证。
- 同一 strategy id + 同一评分逻辑下，评分缓存可复用；变体只改 policy 系统属性。
- 启动参数固定加 scheduler/data warmup skip，避免回测期间触发采集。
"""
from __future__ import annotations

import argparse
import json
import os
import platform
import shutil
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import date, datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

ROOT = Path(__file__).resolve().parent.parent
APP_DIR = ROOT / "free-harness-app"


def jeno() -> str:
    if platform.system() == "Windows":
        return str(Path.home() / ".jeno" / "bin" / "jeno.cmd")
    return shutil.which("jeno") or "jeno"


def kill_tree(proc: subprocess.Popen) -> None:
    if proc.poll() is not None:
        return
    try:
        if platform.system() == "Windows":
            subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           timeout=20)
        else:
            os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass


def wait_port(proc: subprocess.Popen, timeout: float, port_file: Path) -> str:
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError(f"应用提前退出 exit={proc.returncode}")
        try:
            port = port_file.read_text().strip()
            if port:
                return port
        except OSError:
            pass
        time.sleep(1)
    raise RuntimeError(f"等待 {port_file} 超时")


def post_backtest(base: str, strategy: str, start: date, end: date,
                  capital: float, timeout: float, retry_409: int = 900) -> dict:
    from urllib.parse import urlencode
    q = urlencode({"strategy": strategy, "start": start.isoformat(),
                   "end": end.isoformat(), "capital": capital})
    t0 = time.time()
    while True:
        req = urllib.request.Request(f"{base}/api/backtest/run?{q}", method="POST",
                                     data=b"{}", headers={"Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            if e.code == 409 and time.time() - t0 < retry_409:
                time.sleep(10)
                continue
            raise


def run_variant(name: str, props: dict[str, str], args, out_dir: Path) -> dict:
    # 每个变体用独立 HOME（-Dharness.home → HOME/runtime/http.port）：不碰正在运行的服务
    # （~/.free-harness/runtime）的 port 文件，也能稳定找到本变体端口。
    variant_home = out_dir / f".home-{name}"
    shutil.rmtree(variant_home, ignore_errors=True)
    runtime_dir = variant_home / "runtime"
    runtime_dir.mkdir(parents=True, exist_ok=True)
    port_file = runtime_dir / "http.port"
    base_props = {
        "freeway.scheduler.daily.skip": "true",
        "freeway.data.warmup.skip": "true",
        "harness.home": str(variant_home),
    }
    base_props.update(props)
    opts = " ".join(f"-D{k}={v}" for k, v in base_props.items())
    env = os.environ.copy()
    env.pop("HARNESS_RUNTIME_DIR", None)
    env["JAVA_TOOL_OPTIONS"] = ((env.get("JAVA_TOOL_OPTIONS", "") + " " + opts).strip())
    log_path = out_dir / f"{name}.log"
    started = time.time()
    with open(log_path, "w", encoding="utf-8") as log:
        kwargs = {"cwd": str(APP_DIR), "env": env, "stdout": log, "stderr": subprocess.STDOUT}
        if platform.system() == "Windows":
            kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
        else:
            kwargs["start_new_session"] = True
        proc = subprocess.Popen([os.environ.get("COMSPEC", "cmd.exe"), "/c", jeno(), "run"]
                                if platform.system() == "Windows" else [jeno(), "run"], **kwargs)
        try:
            port = wait_port(proc, args.startup_timeout, port_file)
            result = post_backtest(f"http://127.0.0.1:{port}", args.strategy,
                                   date.fromisoformat(args.start), date.fromisoformat(args.end),
                                   args.capital, args.timeout)
            payload = {"name": name, "props": props, "status": "ok",
                       "elapsedSec": round(time.time() - started, 1),
                       "start": args.start, "end": args.end, "result": result}
        except Exception as e:  # noqa: BLE001 - 单变体失败不毁整轮
            payload = {"name": name, "props": props, "status": "error",
                       "elapsedSec": round(time.time() - started, 1),
                       "error": f"{type(e).__name__}: {e}"}
        finally:
            kill_tree(proc)
            shutil.rmtree(variant_home, ignore_errors=True)
    (out_dir / f"{name}.json").write_text(json.dumps(payload, ensure_ascii=False, indent=2),
                                          encoding="utf-8")
    return payload


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--strategy", default="aigu")
    ap.add_argument("--start", required=True)
    ap.add_argument("--end", required=True)
    ap.add_argument("--capital", type=float, default=1_000_000)
    ap.add_argument("--variants", required=True, help="JSON 文件")
    ap.add_argument("--out-dir", default=None)
    ap.add_argument("--timeout", type=float, default=3600)
    ap.add_argument("--startup-timeout", type=float, default=180)
    args = ap.parse_args()

    variants = json.loads(Path(args.variants).read_text(encoding="utf-8"))
    if not isinstance(variants, list):
        raise SystemExit("variants JSON 必须是数组")
    out_dir = Path(args.out_dir or (ROOT / "runtime" / "ablation" /
                                   datetime.now().strftime("%Y%m%d-%H%M%S")))
    out_dir.mkdir(parents=True, exist_ok=True)

    summary = []
    for i, v in enumerate(variants, 1):
        name = v.get("name") or f"v{i}"
        props = {str(k): str(val) for k, val in (v.get("props") or {}).items()}
        print(f"[{i}/{len(variants)}] {name} {props}", file=sys.stderr)
        row = run_variant(name, props, args, out_dir)
        if row["status"] == "ok":
            m = row["result"].get("metrics") or {}
            row["metrics"] = {k: m.get(k) for k in
                              ("totalReturn", "annualizedReturn", "benchmarkReturn", "alpha",
                               "maxDrawdown", "sharpe", "totalTrades")}
            print(f"  {name}: ret={row['metrics']['totalReturn']} "
                  f"dd={row['metrics']['maxDrawdown']} sharpe={row['metrics']['sharpe']} "
                  f"trades={row['metrics']['totalTrades']} ({row['elapsedSec']}s)", file=sys.stderr)
        else:
            print(f"  {name}: ERROR {row['error']}", file=sys.stderr)
        summary.append({k: row.get(k) for k in
                        ("name", "props", "status", "elapsedSec", "metrics", "error")})
        (out_dir / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2),
                                              encoding="utf-8")
    print(out_dir)
    return 0 if all(r["status"] == "ok" for r in summary) else 1


if __name__ == "__main__":
    raise SystemExit(main())
