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
#   4. mvn package 打包 free-harness.jar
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

echo "[4/5] 打包 free-harness.jar..."
# 先 install 再打包：shade 从 .m2 取依赖 jar——只 package 不 install 会打进旧模块类
# （本会话三次踩坑：NoSuchMethodError / usage 丢失，均源于 .m2 与源码不同步）
mvn -o install -DskipTests -q
mvn -o -pl free-harness-app package -DskipTests -q

echo "[5/5] 拷贝 jar → $RELEASE_DIR/bin/free-harness.jar ..."
mkdir -p "$RELEASE_DIR/bin"
# 原子替换：直接 cp 会截断同一 inode，正在运行的 JVM 随后按需读 jar 会踩到半个文件
cp free-harness-app/target/free-harness.jar "$RELEASE_DIR/bin/.free-harness.jar.tmp"
mv -f "$RELEASE_DIR/bin/.free-harness.jar.tmp" "$RELEASE_DIR/bin/free-harness.jar"

echo "✅ 完成: $RELEASE_DIR/bin/free-harness.jar（前后端一体，约 $(du -h "$RELEASE_DIR/bin/free-harness.jar" | cut -f1)）"
echo "   运行: ./$RELEASE_DIR/bin/free.sh        → TUI"
echo "         ./$RELEASE_DIR/bin/free.sh web    → WebUI"
