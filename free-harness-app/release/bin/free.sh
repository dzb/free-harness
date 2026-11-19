#!/usr/bin/env bash
# free-harness 一体化入口 — 后端没起就自动拉起
#
# 用法: bin/free.sh [web] [--url http://host:port] [--stop]
#   无参数 → TUI（终端对话；直接输入文字 = 对话，/diag /inv /bt /search ...）
#   web    → 启动后端并打开 WebUI（浏览器访问；后端保持运行）
#
# 行为：
#   --stop        停止本脚本拉起的后端
#   后端健康检查通过 → 直接进入所选界面
#   后端未运行   → nohup 拉起 bin/free-harness.jar → 轮询 /healthz（首次启动
#                  含数据热身，30–60s）→ 就绪后进入 TUI / WebUI
#   日志         → $HARNESS_DATA_DIR(默认 ~/.free-harness)/logs/backend.log
set -euo pipefail
cd "$(dirname "$0")/.."

JAR="$(ls bin/free-harness.jar 2>/dev/null || ls ./free-harness.jar 2>/dev/null)"
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi

DATA_DIR="${HARNESS_DATA_DIR:-$HOME/.free-harness}"
PORT_FILE="$DATA_DIR/runtime/http.port"
PID_FILE="$DATA_DIR/runtime/app.pid"
LOG_FILE="$DATA_DIR/logs/backend.log"

healthy() { curl -sf -m 2 "$1/healthz" >/dev/null 2>&1; }

discover_base() {
  if [ -n "${URL:-}" ]; then echo "$URL"; return 0; fi
  if [ -f "$PORT_FILE" ]; then echo "http://127.0.0.1:$(cat "$PORT_FILE")"; return 0; fi
  return 1
}

# ── --stop：停掉本脚本拉起的后端 ──
if [ "${1:-}" = "--stop" ]; then
  if [ -f "$PID_FILE" ] && kill "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "✓ 后端已停止 (pid $(cat "$PID_FILE"))"
    rm -f "$PID_FILE"
  else
    echo "无运行中的后端（$PID_FILE 不存在或进程已退出）"
  fi
  exit 0
fi

# ── 界面模式：默认 TUI；`web` → WebUI ──
MODE="tui"
if [ "${1:-}" = "web" ]; then MODE="web"; shift; fi

# ── 解析目标 URL（--url 透传给 TUI）──
BASE=""
if [ "${1:-}" = "--url" ] && [ -n "${2:-}" ]; then BASE="$2"; fi
if [ -z "$BASE" ]; then BASE="$(discover_base || true)"; fi

# ── 后端就绪检查 / 自动拉起 ──
if [ -n "$BASE" ] && healthy "$BASE"; then
  echo "✓ 后端已在运行: $BASE"
else
  echo "● 启动后端（首次启动含数据热身，约 30–60s）…"
  mkdir -p "$DATA_DIR/logs" "$DATA_DIR/runtime"
  # 审计 2026-11-18 P2-2：stdout 日志超 50MB 归档一轮（留 1 份旧档）
  if [ -f "$LOG_FILE" ] && [ "$(stat -c%s "$LOG_FILE" 2>/dev/null || echo 0)" -gt 52428800 ]; then
    mv "$LOG_FILE" "$LOG_FILE.1"
  fi
  nohup java -XX:+UseZGC -Xms512m -Xmx2g -jar "$JAR" >> "$LOG_FILE" 2>&1 &
  echo $! > "$PID_FILE"
  for i in $(seq 1 60); do
    sleep 2
    if [ -z "$BASE" ]; then BASE="$(discover_base || true)"; fi
    if [ -n "$BASE" ] && healthy "$BASE"; then
      echo "✓ 后端就绪: $BASE (pid $(cat "$PID_FILE"))"
      break
    fi
    if [ "$i" -eq 60 ]; then
      echo "✗ 后端 120s 未就绪 — 查日志: $LOG_FILE" >&2
      tail -20 "$LOG_FILE" >&2 || true
      exit 1
    fi
    [ $((i % 5)) -eq 0 ] && echo "  … 等待中 ($((i * 2))s)"
  done
fi

# ── WebUI 模式：打开浏览器后退出（后端保持运行）──
if [ "$MODE" = "web" ]; then
  echo "✓ WebUI: $BASE"
  if [ -n "${DISPLAY:-}${WAYLAND_DISPLAY:-}" ]; then
    if command -v xdg-open >/dev/null 2>&1; then
      xdg-open "$BASE" >/dev/null 2>&1 || true
    elif command -v open >/dev/null 2>&1; then
      open "$BASE" >/dev/null 2>&1 || true
    fi
  fi
  echo "  浏览器打开上面的地址即可；停止后端：$(dirname "$0")/stop.sh"
  exit 0
fi

# ── 默认：进 TUI ──
exec java -cp "$JAR" com.jujin.harness.app.tui.TuiMain --url "$BASE"
