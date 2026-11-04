#!/usr/bin/env bash
# free-harness 停止/状态脚本
# 用法: bin/stop.sh | bin/stop.sh status
set -euo pipefail
HARNESS_HOME="${HARNESS_HOME:-$HOME/.free-harness}"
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

if [ -f "$PID_FILE" ]; then
  PID="$(cat "$PID_FILE")"
  if kill -0 "$PID" 2>/dev/null; then
    kill "$PID"
    for i in $(seq 1 20); do kill -0 "$PID" 2>/dev/null || break; sleep 0.5; done
    kill -9 "$PID" 2>/dev/null || true
    echo "stopped (pid $PID)"
  else
    echo "stale pid file removed"
  fi
  rm -f "$PID_FILE"
else
  echo "no pid file — not started via start.sh"
fi
