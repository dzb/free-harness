#!/bin/bash
# build.sh — jeno 冷启动构建：按依赖序 lock/build/package/publish 本仓 9 个模块。
#
# 为什么需要脚本：模块间依赖以 jeno 原生坐标解析，而解析发生在 workspace 的本地
# target/classes 替换之前——全新克隆的 vendor/ 为空，第一个消费兄弟模块的模块
# 就 lock 不了。freeway 是跨仓库依赖，写绝对 source（https://dzb.github.io/freeway/@2.0.2），
# 不需要镜像（jeno 0.3.5+ 描述符可携带 absolute native source）。
#
# 日常开发不需要它：仓库根的 jeno.ws.toml（本机文件）让根目录的 `jeno build`/`jeno test`
# 一次覆盖全部模块，彼此用兄弟模块的 target/classes。
#
# 用法: ./build.sh [--skip-tests]
# JENO 环境变量可覆盖二进制，默认 ~/.jeno/bin/jeno。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
JENO="${JENO:-$HOME/.jeno/bin/jeno}"
if [ ! -x "$JENO" ] && [ -f "$JENO.cmd" ]; then JENO="$JENO.cmd"; fi
. "$ROOT/scripts/tool-versions.env"
REQUIRED_JENO="${JENO_TOOLCHAIN_VERSION:?missing JENO_TOOLCHAIN_VERSION in scripts/tool-versions.env}"
JENO_VERSION="$("$JENO" --version 2>/dev/null | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1 || true)"
version_ge() {
  local IFS=.
  local a b c x y z
  read -r a b c <<< "$1"
  read -r x y z <<< "$2"
  (( a > x || (a == x && b > y) || (a == x && b == y && c >= z) ))
}
if [ -z "$JENO_VERSION" ] || ! version_ge "$JENO_VERSION" "$REQUIRED_JENO"; then
  echo "需要 jeno >= $REQUIRED_JENO（当前: ${JENO_VERSION:-未找到}）" >&2
  echo "安装: curl -fsSL https://github.com/dzb/jeno-cargo/releases/download/v${REQUIRED_JENO}/install.sh | bash" >&2
  exit 1
fi
echo "==> jeno $JENO_VERSION (required >= $REQUIRED_JENO)"
VENDOR="$ROOT/vendor"
VENDOR_ARG="$VENDOR"
if command -v cygpath >/dev/null 2>&1; then
  VENDOR_ARG="$(cygpath -w "$VENDOR")"
fi
MODULES="free-harness-kernel free-harness-testkit free-harness-agent free-harness-market free-harness-infra free-harness-backtest free-harness-strategy free-harness-diagnosis free-harness-app"
RUN_TESTS=1
[ "${1:-}" = "--skip-tests" ] && RUN_TESTS=0

mkdir -p "$VENDOR"

# 后端构建标记（build-info.properties，构建产物、已 gitignore）。
# 打包后删除，避免后续直接 `jeno package` 把上一次构建的旧 stamp 打进 jar。
STAMP_FILE="$ROOT/free-harness-app/src/main/resources/build-info.properties"
cleanup_stamp() { rm -f "$STAMP_FILE"; }
trap cleanup_stamp EXIT
bash "$ROOT/scripts/write-java-build-info.sh"

for m in $MODULES; do
  echo "==> $m"
  ( cd "$ROOT/$m"
    "$JENO" lock
    "$JENO" build
    if [ "$RUN_TESTS" = 1 ] && [ "$m" != "free-harness-app" ]; then "$JENO" test; fi
    "$JENO" package
    if [ "$m" != "free-harness-app" ]; then
      "$JENO" publish "local:$VENDOR_ARG"
    fi
  )
done

echo "==> app uber jar"
( cd "$ROOT/free-harness-app" && "$JENO" package --uber )

# jeno --uber 只合并文件、不写目录条目；freeway 的 MigrationRunner 通过
# classLoader.getResources("db/migration/") 扫描迁移，缺少该目录条目会在启动时
# 误判「已应用迁移的 SQL 文件丢失」。打包后补回目录条目。
UBER_JAR="$(ls -1t "$ROOT"/free-harness-app/target/dist/free-harness-app-*-uber.jar | head -1)"
jar uf "$UBER_JAR" -C "$ROOT/free-harness-app/src/main/resources" db/migration

echo "✅ 完成: $UBER_JAR"
