#!/usr/bin/env bash
# 一键构建：前端生产构建 → 拷入后端 resources → 打包前后端一体 jar
#
# 用法: ./scripts/build-frontend.sh
# 产物: free-harness-app/target/free-harness.jar（含前端页面 + /api）
#
# 流程:
#   1. 前端依赖安装（node_modules 已存在则跳过）
#   2. npm run build（vue-tsc 严格检查 + vite 生产构建）→ dist/
#   3. 拷贝 dist → free-harness-app/src/main/resources/frontend/
#      （AppModule 已挂载 StaticResourceMount classpath /frontend + SPA fallthrough）
#   4. mvn package 打包 free-harness.jar
set -euo pipefail
cd "$(dirname "$0")/.."

FRONTEND=free-harness-frontend
RESOURCES=free-harness-app/src/main/resources/frontend

echo "[1/4] 前端依赖安装..."
if [ ! -d "$FRONTEND/node_modules" ]; then
  (cd "$FRONTEND" && npm install --registry=https://registry.npmmirror.com)
else
  echo "      node_modules 已存在，跳过 install"
fi

echo "[2/4] 前端生产构建..."
(cd "$FRONTEND" && npm run build)

echo "[3/4] 拷贝 dist → $RESOURCES ..."
rm -rf "$RESOURCES"
mkdir -p "$RESOURCES"
cp -r "$FRONTEND/dist/"* "$RESOURCES/"

echo "[4/4] 打包 free-harness.jar..."
# 全量 reactor 打包——-pl 单模块会吃 .m2 里的旧模块 jar（本会话两次 NoSuchMethodError 的根因）
mvn -o package -DskipTests -q

echo "✅ 完成: free-harness-app/target/free-harness.jar（前后端一体，约 $(du -h free-harness-app/target/free-harness.jar | cut -f1)）"
echo "   运行: java -jar free-harness-app/target/free-harness.jar  →  端口见 ~/.free-harness/runtime/http.port"
