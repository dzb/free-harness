#!/usr/bin/env bash
# 一键构建：前端生产构建 → 拷入后端 resources → 打包前后端一体 jar
#
# 用法: ./scripts/build-frontend.sh
# 产物: dist/bin/free-harness.jar（含前端页面 + /api），dist/ 即可直接运行
#
# 流程:
#   1. 前端依赖安装（node_modules 已存在则跳过）
#   2. npm run build（vue-tsc 严格检查 + vite 生产构建）→ dist/
#   3. 拷贝 dist → free-harness-app/src/main/resources/frontend/
#      （AppModule 已挂载 StaticResourceMount classpath /frontend + SPA fallthrough）
#   4. jeno 构建 8 模块并打 uber jar
#   5. 拷贝 jar → dist/bin/free-harness.jar（发行目录，free.sh 直接启动它）
set -euo pipefail
cd "$(dirname "$0")/.."

FRONTEND=free-harness-frontend
RESOURCES=free-harness-app/src/main/resources/frontend
RELEASE_DIR=dist

echo "[1/5] 前端依赖安装..."
if [ ! -d "$FRONTEND/node_modules" ]; then
  (cd "$FRONTEND" && npm install --registry=https://registry.npmmirror.com)
else
  echo "      node_modules 已存在，跳过 install"
fi

echo "[2/5] 前端生产构建..."
(cd "$FRONTEND" && npm run build)

echo "[3/5] 拷贝 dist → $RESOURCES ..."
rm -rf "$RESOURCES"
mkdir -p "$RESOURCES"
cp -r "$FRONTEND/dist/"* "$RESOURCES/"

echo "[4/5] jeno 构建（vendor 镜像 + 8 模块 + uber jar）..."
[ -f jeno.ws.toml ] || ~/.jeno/bin/jeno init --ws
JENO="${JENO:-$HOME/.jeno/bin/jeno}" ./build.sh --skip-tests

echo "[5/5] 拷贝 jar → $RELEASE_DIR/bin/free-harness.jar ..."
mkdir -p "$RELEASE_DIR/bin"
UBER=$(ls -1t free-harness-app/target/dist/free-harness-app-*-uber.jar | head -1)
# 原子替换：直接 cp 会截断同一 inode，正在运行的 JVM 随后按需读 jar 会踩到半个文件
cp "$UBER" "$RELEASE_DIR/bin/.free-harness.jar.tmp"
mv -f "$RELEASE_DIR/bin/.free-harness.jar.tmp" "$RELEASE_DIR/bin/free-harness.jar"
# jeno uber jar 不写目录条目，而 Freeway 迁移扫描用 ClassLoader.getResources("db/migration/")：
# 缺目录条目 → 扫描为空 → 已应用迁移被判“文件从 classpath 消失”，启动失败。
python3 -I scripts/normalize-jar.py "$RELEASE_DIR/bin/free-harness.jar"

echo "✅ 完成: $RELEASE_DIR/bin/free-harness.jar（前后端一体，约 $(du -h "$RELEASE_DIR/bin/free-harness.jar" | cut -f1)）"
echo "   运行: ./$RELEASE_DIR/bin/free.sh        → TUI"
echo "         ./$RELEASE_DIR/bin/free.sh web    → WebUI"
