#!/usr/bin/env bash
# free-harness TUI — agent 全流程终端客户端
# 用法: bin/free.sh [--url http://host:port]
#   直接输入文字 = 对话（工具循环；待审批时终端内 y/n）
#   /diag <code> | /inv | /bt | /search | /alerts | /tools | /quit
set -euo pipefail
cd "$(dirname "$0")/.."

JAR="$(ls bin/free-harness.jar 2>/dev/null || ls ./free-harness.jar 2>/dev/null)"
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi

PORT_FILE="${HARNESS_DATA_DIR:-$HOME/.free-harness}/runtime/http.port"
if [ -n "${1:-}" ] && [ "$1" != "--url" ]; then
  : # 非 --url 参数（兼容未来）
fi
if [ -z "${URL:-}" ] && [ -f "$PORT_FILE" ]; then
  exec java -cp "$JAR" com.jujin.harness.tui.TuiMain --url "http://127.0.0.1:$(cat "$PORT_FILE")" "$@"
fi
exec java -cp "$JAR" com.jujin.harness.tui.TuiMain "$@"
