#!/usr/bin/env bash
# ACP v1 只读 stdio 宿主：stdout 只出协议，日志走 stderr。
# 用法: bin/free-acp.sh [额外 JVM/应用参数]
set -euo pipefail
cd "$(dirname "$0")/.."
JAR="$(ls bin/free-harness.jar 2>/dev/null || true)"
if [ -z "${JAR:-}" ]; then JAR="$(ls ./free-harness.jar 2>/dev/null || true)"; fi
if [ -z "${JAR:-}" ]; then echo "free-harness.jar not found under bin/" >&2; exit 1; fi
exec java ${JAVA_OPTS:-} -jar "$JAR" acp "$@"
