#!/usr/bin/env bash
# 沙箱冒烟验收：隔离路径整容器启动 shaded jar，校验数据布局落点与基础端点。
#
# 用法: scripts/smoke-boot.sh [jar 路径]
#   缺省 jar: free-harness-app/target/free-harness.jar
#
# 验收点（任一失败 exit 1）:
#   1. 沙箱内启动成功（/healthz 200）
#   2. 两处数据目录落点正确（HOME 下 runtime/http.port、accounts/；DATA_DIR 下 market.db/experiments.db）
#   3. Python harness_layout 与 Java DataLayout 同 env 解析对齐
#
# 注意：路径隔离必须走 -D 系统属性（harness.home / harness.data.dir / user.home），
# $HOME 环境变量不在 freeway 的解析链里——设它没用。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# 默认用 build-frontend.sh 已归一化的发行 jar；raw uber jar 缺目录条目，
# 不能直接用于迁移扫描（见 AGENTS「发行物」）。
JAR="${1:-$ROOT/dist/bin/free-harness.jar}"
if [ ! -f "$JAR" ]; then
  JAR="$(ls -1t "$ROOT"/free-harness-app/target/dist/free-harness-app-*-uber.jar 2>/dev/null | head -1)"
  echo "⚠ 未找到 dist/bin/free-harness.jar，使用未归一化 uber jar；建议先运行 scripts/build-frontend.sh" >&2
fi
[ -f "$JAR" ] || { echo "jar 不存在: $JAR（先 ./build.sh 或 scripts/build-frontend.sh）" >&2; exit 1; }

SB="$(mktemp -d "${TMPDIR:-/tmp}/fh-smoke.XXXXXX")"
HOME_SB="$SB/home"; DATA_SB="$SB/data"; mkdir -p "$HOME_SB" "$DATA_SB"
LOG="$SB/boot.log"
cleanup() { [ -n "${JPID:-}" ] && { kill "$JPID" 2>/dev/null || true; wait "$JPID" 2>/dev/null || true; }; }
trap cleanup EXIT

echo "[1/3] 沙箱启动 $JAR（home=$HOME_SB data=$DATA_SB）"
# -Duser.home 指向沙箱：旧 XDG 布局收编（LayoutMigration）只看沙箱内的 user.home，不碰真实用户目录
java -Dharness.home="$HOME_SB" -Dharness.data.dir="$DATA_SB" -Duser.home="$SB" \
     -XX:+UseZGC -Xmx512m -jar "$JAR" >"$LOG" 2>&1 &
JPID=$!

PORT=""
for _ in $(seq 1 60); do
  sleep 2
  PORT="$(cat "$HOME_SB/runtime/http.port" 2>/dev/null || true)"
  [ -n "$PORT" ] && curl -sf "http://127.0.0.1:$PORT/healthz" >/dev/null 2>&1 && break
done
[ -n "$PORT" ] || { echo "❌ 启动超时/未监听 — tail $LOG"; tail -20 "$LOG"; exit 1; }
curl -sf "http://127.0.0.1:$PORT/healthz" | grep -q '"ok"' || { echo "❌ /healthz 非 ok"; exit 1; }
echo "  ✅ /healthz ok（端口 $PORT，首启自举进度见 GET /api/data/backfill/progress）"

echo "[2/3] 数据布局落点"
for f in "$DATA_SB/market.db" "$DATA_SB/experiments.db" "$HOME_SB/runtime/http.port" "$HOME_SB/accounts"; do
  [ -e "$f" ] || { echo "  ❌ 缺 $f"; exit 1; }
done
echo "  ✅ DATA_DIR market.db/experiments.db + HOME runtime/accounts 就位"

echo "[3/3] Python harness_layout 对齐"
PARITY=$(cd "$ROOT/scripts" && HARNESS_HOME="$HOME_SB" HARNESS_DATA_DIR="$DATA_SB" \
  python3 -I -c "import sys; sys.path.insert(0,'.'); import harness_layout as h; print(h.market_db())")
[ "$PARITY" = "$DATA_SB/market.db" ] || { echo "  ❌ python 解析 $PARITY ≠ $DATA_SB/market.db"; exit 1; }
echo "  ✅ market_db() = $PARITY"

echo "✅ 冒烟验收通过（沙箱 $SB 已保留，可查 boot.log）"
