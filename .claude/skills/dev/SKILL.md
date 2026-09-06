---
name: dev
description: Start the full free-harness dev environment (backend + frontend) with cleanup
---

# Dev: 启动 free-harness 前后端联调

## 前置条件

- JDK 25+
- Maven 3.8+
- Node.js (npm)
- 工作目录(仓库根): `/home/dzb/Projects/free-harness`（所有命令从根目录执行,不要 cd 进子目录，前端命令除外）

## 步骤

### 1. 清理端口(Linux)

```bash
# 后端随机端口（见 runtime/http.port）+ 3000-3002(Vite)
PORT=$(cat ~/.free-harness/runtime/http.port 2>/dev/null || echo 8080)
for port in ${PORT} 3000 3001 3002; do fuser -k ${port}/tcp 2>/dev/null; done
sleep 2
```

> 无需清理数据库锁：本项目**不用 H2/JDBC**（`AgentApp` 只装 App/Data/Analysis/Flow/Http 模块，无 `DbModule`）。持久化全是文件存储——`~/.free-harness/` 下的二进制 `.bin` K线、JSONL 缓存、JSON。不存在 `stockdb.*.db`。

### 2. 确保 Freeway 依赖最新(可选)

```bash
# 拉取 Freeway 框架最新 snapshot（-U 用 settings.xml 里的 Sonatype snapshots 仓库）
mvn -U dependency:resolve -pl free-harness-app -q
```

### 3. 编译

```bash
# 增量编译全部模块；改了 pom/依赖时可加 install 刷新本地仓库 jar
mvn -T 1C -DskipTests install -q
```

### 4. 启动后端(后台 + 日志)

```bash
# exec:java 方式（开发常用）
nohup mvn -pl free-harness-app exec:java \
  -Dexec.mainClass=com.jujin.harness.app.AgentApp > /tmp/fa-backend.log 2>&1 &

# 或用 shaded uber-jar：mvn -pl free-harness-app package -DskipTests 后
# nohup java -jar free-harness-app/target/free-harness.jar > /tmp/fa-backend.log 2>&1 &
```

后端监听随机端口（`freeway.http.server.port` 默认为 0，可经 cascade 指定固定端口）。启动含数据热身(采集/衍生板块),**约 30–40s** 才就绪；看到日志 `Freeway Harness started on http://localhost:PORT` 即可，实际端口同时写入 `~/.free-harness/runtime/http.port`（CLI/前端/脚本自动发现）。
banner 里 `LLM: enabled/disabled` 表示是否检测到 LLM key。

### 5. 启动前端(后台 + 日志)

```bash
cd free-harness-frontend && npm install --no-fund --no-audit \
  && nohup npm run dev > /tmp/fa-frontend.log 2>&1 &
```

Vite 输出 `Local: http://localhost:3000/`（端口被占会自动 +1）。前端经 **Vite 代理** `/api → 后端发现端口`（启动时读 `runtime/http.port`，`stores/market.ts` 用相对 `/api`）。

### 6. 验证联调

```bash
BASE=http://localhost:$(cat ~/.free-harness/runtime/http.port)
curl -s $BASE/healthz                       # → {"status":"ok"}
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:3000/   # → 200
curl -s $BASE/api/analysis/health           # LLM/诊断就绪状态
```

### 7. 停止

```bash
PORT=$(cat ~/.free-harness/runtime/http.port 2>/dev/null || echo 8080)
for port in ${PORT} 3000 3001 3002; do fuser -k ${port}/tcp 2>/dev/null; done
```

## 注意事项

- **LLM key**：设 `DEEPSEEK_API_KEY` 或 `LLM_API_KEY`（env / `-D` / `~/.free-harness/config.json`）以启用诊断/聊天；未设时 banner 显示 `LLM: disabled`，chat/diagnosis 返回 503。完整配置项见 `docs/configuration.md`。
- `~/.m2/settings.xml` 已配置 Sonatype snapshots 仓库，`-U` 可自动拉取框架最新 snapshot。
- 数据源(东财 push2.* / mootdx)偶发抓取失败,warmup 日志会有 WARN(BufferUnderflow / header parser 等),不影响启动——属已知的外部数据源抖动。
