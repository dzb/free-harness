#!/usr/bin/env bash
# free-harness 启动脚本 — 前台运行
# 用法: bin/start.sh [--foreground]
set -euo pipefail
cd "$(dirname "$0")/.."

# 与 free.sh / DataLayout 同一口径：显式 HARNESS_DATA_DIR/HARNESS_HOME > legacy ~/.free-harness > XDG
if [ -n "${HARNESS_DATA_DIR:-}" ]; then DATA_DIR="$HARNESS_DATA_DIR"
elif [ -n "${HARNESS_HOME:-}" ]; then DATA_DIR="$HARNESS_HOME"
elif [ -d "$HOME/.free-harness" ]; then DATA_DIR="$HOME/.free-harness"
else DATA_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/free-harness"; fi
if [ -n "${HARNESS_DATA_DIR:-}" ] || [ -n "${HARNESS_HOME:-}" ] || [ -d "$HOME/.free-harness" ]; then LEGACY=1; else LEGACY=""; fi
RUNTIME_DIR="${HARNESS_RUNTIME_DIR:-${XDG_RUNTIME_DIR:+$XDG_RUNTIME_DIR/free-harness}}"
RUNTIME_DIR="${RUNTIME_DIR:-$DATA_DIR/runtime}"
if [ -n "${HARNESS_LOG_DIR:-}" ]; then LOG_DIR="$HARNESS_LOG_DIR"
elif [ -n "$LEGACY" ]; then LOG_DIR="$DATA_DIR/logs"
else LOG_DIR="${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs"; fi
JAR="$(ls bin/free-harness.jar 2>/dev/null || ls ./free-harness.jar 2>/dev/null)"
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi
mkdir -p "$LOG_DIR" "$RUNTIME_DIR"
chmod 700 "$RUNTIME_DIR" 2>/dev/null || true

PORT_FILE="$RUNTIME_DIR/http.port"
PID_FILE="$RUNTIME_DIR/app.pid"
# 最近一次启动指针：与易失目录同口径，stop/free.sh 共享
LAST_LAUNCH="$RUNTIME_DIR/last-launch"
if [ -f "$PORT_FILE" ] && curl -sf -m 2 "http://localhost:$(cat "$PORT_FILE")/healthz" >/dev/null 2>&1; then
  echo "free-harness already running on port $(cat "$PORT_FILE")"
  exit 0
fi

JAVA_ARGS=(-XX:+UseZGC -Xms512m -Xmx6g)
if [ -n "${HARNESS_HOME:-}" ] && [ -z "${HARNESS_DATA_DIR:-}" ]; then
  JAVA_ARGS+=("-Dharness.data.dir=$DATA_DIR")
fi
if [ "${1:-}" = "--foreground" ]; then
  exec java "${JAVA_ARGS[@]}" -jar "$JAR"
fi

# 审计 2026-11-18 P2-2：stdout 日志纯追加无轮转——超 50MB 归档一轮（留 1 份旧档）
APP_LOG="$LOG_DIR/app.log"
if [ -f "$APP_LOG" ] && [ "$(stat -c%s "$APP_LOG" 2>/dev/null || echo 0)" -gt 52428800 ]; then
  mv "$APP_LOG" "$APP_LOG.1"
fi
nohup java "${JAVA_ARGS[@]}" -jar "$JAR" >> "$APP_LOG" 2>&1 &
PID=$!
# pid 文件两行：pid + 本实例的数据目录（stop 时校验，防误停别的实例）
printf '%s\ndata_dir=%s\n' "$PID" "$DATA_DIR" > "$PID_FILE"
mkdir -p "$(dirname "$LAST_LAUNCH")"
printf 'pid=%s\ndata_dir=%s\nport_file=%s\n' "$PID" "$DATA_DIR" "$PORT_FILE" > "$LAST_LAUNCH"
echo "free-harness starting (pid $PID) — port lands in $PORT_FILE"
