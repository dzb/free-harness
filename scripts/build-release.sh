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

echo "[1/4] 前端构建..."
./scripts/build-frontend.sh

echo "[2/4] 组装发行包（dist/ 模板 + uber jar）..."
STAGE="free-harness-app/target/release-stage"
rm -rf "$STAGE"
mkdir -p "$STAGE/free-harness/bin"
cp dist/bin/*.sh dist/bin/*.service "$STAGE/free-harness/bin/"
cp dist/config.example.json dist/config.example.toml dist/README.md "$STAGE/free-harness/"
cp dist/bin/free-harness.jar "$STAGE/free-harness/bin/"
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
