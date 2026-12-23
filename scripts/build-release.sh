#!/usr/bin/env bash
# 一键发行：前端构建（含 jeno uber jar）→ 组装发行包 → setup 脚本版本化
# 产物: free-harness-app/target/free-harness-release.tar.gz|zip + setup.sh（版本已锚定）
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION="${1:-}"
if [ -z "$VERSION" ]; then
  echo "用法: scripts/build-release.sh v0.2.0"
  exit 1
fi
APP_VERSION="$(grep -m1 '^version[[:space:]]*=' free-harness-app/jeno.toml \
  | sed -E 's/.*"([^"]+)".*/\1/')"
FE_VERSION="$(node -p "require('./free-harness-frontend/package.json').version")"
if [ "$VERSION" != "v$APP_VERSION" ] || [ "$APP_VERSION" != "$FE_VERSION" ]; then
  echo "版本不一致：参数=$VERSION app=$APP_VERSION frontend=$FE_VERSION" >&2
  echo "请用 v$APP_VERSION 作为发布 tag，或先统一版本号" >&2
  exit 1
fi

echo "[1/4] 前端构建..."
./scripts/build-frontend.sh

echo "[2/4] 组装发行包（dist/ 模板 + 归一化 uber jar）..."
JAR="dist/bin/free-harness.jar"
[ -f "$JAR" ] || { echo "缺少 $JAR" >&2; exit 1; }
unzip -p "$JAR" build-info.properties | grep -q "^version=$APP_VERSION$" \
  || { echo "$JAR 的 build-info 版本不是 $APP_VERSION" >&2; exit 1; }
unzip -l "$JAR" | grep -q 'db/migration/$' \
  || { echo "$JAR 缺 db/migration 目录条目（未 normalize？）" >&2; exit 1; }
STAGE="free-harness-app/target/release-stage"
rm -rf "$STAGE"
mkdir -p "$STAGE/free-harness/bin"
cp dist/bin/*.sh dist/bin/*.service "$STAGE/free-harness/bin/"
# Windows 运行入口薄封装（与 .sh 并存；lib 随带，ps1 只转发不复制逻辑）
cp dist/bin/*.ps1 "$STAGE/free-harness/bin/"
mkdir -p "$STAGE/free-harness/scripts/lib"
cp scripts/lib/Invoke-HarnessBash.ps1 "$STAGE/free-harness/scripts/lib/"
cp dist/config.example.json dist/config.example.toml dist/README.md "$STAGE/free-harness/"
cp dist/bin/free-harness.jar "$STAGE/free-harness/bin/"
# 分析层导出能力：发行包随带 Python 导出/读取脚本与依赖声明（不依赖仓库 checkout）
mkdir -p "$STAGE/free-harness/scripts"
cp scripts/analytics_export.py scripts/analytics_read.py scripts/harness_layout.py \
   scripts/requirements-analytics.txt "$STAGE/free-harness/scripts/"
chmod +x "$STAGE/free-harness/bin/"*.sh
tar -czf free-harness-app/target/free-harness-release.tar.gz -C "$STAGE" free-harness
(cd "$STAGE" && zip -qr ../free-harness-release.zip free-harness)

echo "[3/4] 版本化 setup 脚本..."
sed "s/__VERSION__/$VERSION/" dist/setup.sh \
  > free-harness-app/target/setup.sh
chmod +x free-harness-app/target/setup.sh

echo "[4/4] 完成。发布物:"
echo "  free-harness-app/target/free-harness-release.tar.gz"
echo "  free-harness-app/target/free-harness-release.zip"
echo "  free-harness-app/target/setup.sh"
echo ""
echo "发布步骤:"
echo "  1. GitHub Releases 创建 $VERSION，上传以上三个文件"
echo "  2. 安装: curl -fsSL https://github.com/dzb/free-harness/releases/download/$VERSION/setup.sh | bash"
echo "  3. （可选 systemd）安装命令追加 --with-systemd"
