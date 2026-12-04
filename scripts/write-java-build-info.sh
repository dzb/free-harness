#!/usr/bin/env bash
# 生成后端构建来源标记 → free-harness-app/src/main/resources/build-info.properties
#
# 由 build.sh 调用；本地直接 jeno build 不生成，BuildInfo 会回退到 dev。
# 该文件是构建产物，已加入 .gitignore，不提交。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/free-harness-app/src/main/resources/build-info.properties"

VERSION="$(grep -m1 '^version[[:space:]]*=' "$ROOT/free-harness-app/jeno.toml" \
  | sed -E 's/.*"([^"]+)".*/\1/')"
COMMIT="$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo unknown)"
BRANCH="$(git -C "$ROOT" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)"
DIRTY="false"
if [ -n "$(git -C "$ROOT" status --porcelain 2>/dev/null || true)" ]; then
  DIRTY="true"
fi
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
JAVA_VERSION="$(java -version 2>&1 | head -1 | sed -E 's/.*version "([^"]+)".*/\1/')"

mkdir -p "$(dirname "$OUT")"
cat > "$OUT" <<EOF
version=$VERSION
commit=$COMMIT
branch=$BRANCH
builtAt=$BUILT_AT
dirty=$DIRTY
javaVersion=$JAVA_VERSION
EOF

echo "==> build stamp: $VERSION @ $COMMIT ($BRANCH, dirty=$DIRTY)"
