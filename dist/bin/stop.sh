#!/usr/bin/env bash
# free-harness 停止/状态脚本
# 用法: bin/stop.sh | bin/stop.sh status
set -euo pipefail
# 与 start.sh / free.sh 同一口径：HARNESS_DATA_DIR 优先，HARNESS_HOME 兼容旧用法
HARNESS_HOME="${HARNESS_DATA_DIR:-${HARNESS_HOME:-$HOME/.free-harness}}"
PID_FILE="$HARNESS_HOME/runtime/app.pid"
PORT_FILE="$HARNESS_HOME/runtime/http.port"

port_health() {
  [ -f "$PORT_FILE" ] && curl -sf -m 2 "http://localhost:$(cat "$PORT_FILE")/healthz" >/dev/null 2>&1
}

if [ "${1:-}" = "status" ]; then
  if port_health; then
    echo "running (port $(cat "$PORT_FILE"))"
  else
    echo "not running"
    exit 1
  fi
  exit 0
fi

# 全局「最近一次启动」指针（固定位置，不随 HARNESS_DATA_DIR 变）
LAST_LAUNCH="$HOME/.free-harness/runtime/last-launch"
LL_DATA="$(sed -n 's/^data_dir=//p' "$LAST_LAUNCH" 2>/dev/null || true)"
LL_PID="$(sed -n 's/^pid=//p' "$LAST_LAUNCH" 2>/dev/null || true)"
if [ -n "$LL_DATA" ] && [ "$LL_DATA" != "$HARNESS_HOME" ]; then
  if [ -n "${HARNESS_DATA_DIR:-}" ]; then
    # 显式指定 HARNESS_DATA_DIR = 明确意图 → 只提醒，按指定目标处理
    echo "提示：最近启动的是 $LL_DATA 的实例；本次显式指定 $HARNESS_HOME，按指定目标处理" >&2
  else
    # 走默认路径 → 一个都别停（换 env 跑 --stop 会误停默认位置那个实例）
    echo "拒绝停止：最近启动的是 $LL_DATA 的实例（pid $LL_PID）" >&2
    echo "  本次的数据目录: $HARNESS_HOME（不是最近启动的那个）" >&2
    echo "  要停它请带 HARNESS_DATA_DIR 重跑: HARNESS_DATA_DIR=$LL_DATA $0" >&2
    exit 1
  fi
fi

if [ -f "$PID_FILE" ]; then
  # pid 文件两行：第 1 行 pid，第 2 行 data_dir=（老版本只有 pid 一行）
  PID="$(head -n1 "$PID_FILE" | tr -dc '0-9')"
  RECORDED="$(sed -n '2s/^data_dir=//p' "$PID_FILE" 2>/dev/null || true)"
  if [ -n "$RECORDED" ] && [ "$RECORDED" != "$HARNESS_HOME" ]; then
    echo "拒绝停止：$PID_FILE 记录的是另一个实例" >&2
    echo "  记录的数据目录: $RECORDED" >&2
    echo "  本次的数据目录: $HARNESS_HOME" >&2
    exit 1
  fi
  if [ -n "$PID" ] && kill -0 "$PID" 2>/dev/null; then
    kill "$PID"
    for i in $(seq 1 20); do kill -0 "$PID" 2>/dev/null || break; sleep 0.5; done
    kill -9 "$PID" 2>/dev/null || true
    echo "stopped (pid $PID)"
  else
    echo "stale pid file removed"
  fi
  rm -f "$PID_FILE"
else
  # 目标目录没有实例记录；最近启动的是别处 → 拒绝（别让人以为"已经停了"）
  if [ -n "$LL_DATA" ] && [ "$LL_DATA" != "$HARNESS_HOME" ]; then
    echo "拒绝停止：目标目录没有运行中的实例（$PID_FILE 不存在）" >&2
    echo "  最近启动的是 $LL_DATA 的实例（pid $LL_PID）；要停它请带 HARNESS_DATA_DIR=$LL_DATA 重跑" >&2
    exit 1
  fi
  echo "no pid file — not started via start.sh"
fi

# 指针确实指向本次实例才删（别人的记录不动）
if [ -n "$LL_DATA" ] && [ "$LL_DATA" = "$HARNESS_HOME" ]; then rm -f "$LAST_LAUNCH"; fi
