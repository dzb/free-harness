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
# 生成物/锁文件不算 dirty：官方发布脚本会先写前端 resources、jeno lock 会重写本机路径。
# 只看真实源码/文档/配置改动，避免干净树构建也报 dirty=true。
STATUS="$(git -C "$ROOT" status --porcelain --untracked-files=no 2>/dev/null || true)"
DIRTY="false"
if printf '%s\n' "$STATUS" \
    | grep -vE 'free-harness-app/src/main/resources/frontend/|(^|/)jeno\.lock$' \
    | grep -q .; then
  DIRTY="true"
fi
# 默认用 commit 时间而不是墙钟，保证同一 commit 的重复构建字节一致；
# 需要外部可复现构建时传 SOURCE_DATE_EPOCH。
COMMIT_TIME="$(git -C "$ROOT" show -s --format=%cI HEAD 2>/dev/null || echo unknown)"
if [ -n "${SOURCE_DATE_EPOCH:-}" ]; then
  if BUILT_AT="$(date -u -r "$SOURCE_DATE_EPOCH" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)"; then :
  elif BUILT_AT="$(date -u -d "@$SOURCE_DATE_EPOCH" +%Y-%m-%dT%H:%M:%SZ 2>/dev/null)"; then :
  else BUILT_AT="$COMMIT_TIME"; fi
else
  BUILT_AT="$COMMIT_TIME"
fi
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
