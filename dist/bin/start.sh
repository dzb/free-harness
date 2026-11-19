#!/usr/bin/env bash
# free-harness 启动脚本 — 前台运行
# 用法: bin/start.sh [--foreground]
set -euo pipefail
cd "$(dirname "$0")/.."

# 与 free.sh 同一口径：HARNESS_DATA_DIR 优先，HARNESS_HOME 兼容旧用法
HARNESS_HOME="${HARNESS_DATA_DIR:-${HARNESS_HOME:-$HOME/.free-harness}}"
JAR="$(ls bin/free-harness.jar 2>/dev/null || ls ./free-harness.jar 2>/dev/null)"
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi
mkdir -p "$HARNESS_HOME/logs" "$HARNESS_HOME/store" "$HARNESS_HOME/runtime"

PORT_FILE="$HARNESS_HOME/runtime/http.port"
PID_FILE="$HARNESS_HOME/runtime/app.pid"
# 全局「最近一次启动」指针（固定位置，不随 HARNESS_DATA_DIR 变）——stop 据此拒绝误停
LAST_LAUNCH="$HOME/.free-harness/runtime/last-launch"
if [ -f "$PORT_FILE" ] && curl -sf -m 2 "http://localhost:$(cat "$PORT_FILE")/healthz" >/dev/null 2>&1; then
  echo "free-harness already running on port $(cat "$PORT_FILE")"
  exit 0
fi

if [ "${1:-}" = "--foreground" ]; then
  exec java -XX:+UseZGC -Xms512m -Xmx2g -jar "$JAR"
fi

# 审计 2026-11-18 P2-2：stdout 日志纯追加无轮转——超 50MB 归档一轮（留 1 份旧档）
APP_LOG="$HARNESS_HOME/logs/app.log"
if [ -f "$APP_LOG" ] && [ "$(stat -c%s "$APP_LOG" 2>/dev/null || echo 0)" -gt 52428800 ]; then
  mv "$APP_LOG" "$APP_LOG.1"
fi
nohup java -XX:+UseZGC -Xms512m -Xmx2g -jar "$JAR" >> "$APP_LOG" 2>&1 &
PID=$!
# pid 文件两行：pid + 本实例的数据目录（stop 时校验，防误停别的实例）
printf '%s\ndata_dir=%s\n' "$PID" "$HARNESS_HOME" > "$PID_FILE"
mkdir -p "$(dirname "$LAST_LAUNCH")"
printf 'pid=%s\ndata_dir=%s\nport_file=%s\n' "$PID" "$HARNESS_HOME" "$PORT_FILE" > "$LAST_LAUNCH"
echo "free-harness starting (pid $PID) — port lands in $PORT_FILE"
