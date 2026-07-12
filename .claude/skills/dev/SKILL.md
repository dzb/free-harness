---
name: dev
description: Start the full freeway-agent dev environment (backend + frontend) with cleanup
---

# Dev: 启动 freeway-agent 前后端联调

## 前置条件

- JDK 25+
- Maven 3.8+
- Node.js (npm)
- 工作目录(仓库根): `/home/bob/Projects/freeway-agent`（所有命令从根目录执行,不要 cd 进子目录，前端命令除外）

## 步骤

### 1. 清理端口(Linux)

```bash
# 杀掉占用 8080(后端) 与 3000-3002(Vite) 的进程
for port in 8080 3000 3001 3002; do fuser -k ${port}/tcp 2>/dev/null; done
sleep 2
```

> 无需清理数据库锁：本项目**不用 H2/JDBC**（`AgentApp` 只装 App/Data/Analysis/Flow/Http 模块，无 `DbModule`）。持久化全是文件存储——`~/.freeway-agent/` 下的二进制 `.bin` K线、JSONL 缓存、JSON。不存在 `stockdb.*.db`。

### 2. 确保 Freeway 依赖最新(可选)

```bash
# 拉取 Freeway 框架最新 snapshot（-U 用 settings.xml 里的 Sonatype snapshots 仓库）
mvn -U dependency:resolve -pl freeway-agent-app -q
```

### 3. 编译

```bash
# 增量编译全部模块；改了 pom/依赖时可加 install 刷新本地仓库 jar
mvn -T 1C -DskipTests install -q
```

### 4. 启动后端(后台 + 日志)

```bash
# exec:java 方式（开发常用）
nohup mvn -pl freeway-agent-app exec:java \
  -Dexec.mainClass=com.jujin.agent.app.AgentApp > /tmp/fa-backend.log 2>&1 &

# 或用 shaded uber-jar：mvn -pl freeway-agent-app package -DskipTests 后
# nohup java -Djava.net.preferIPv4Stack=true -jar \
#   freeway-agent-app/target/freeway-agent.jar > /tmp/fa-backend.log 2>&1 &
#
# 注意: -Djava.net.preferIPv4Stack=true 可防止某些环境下
# IPv6 DNS 解析失败导致 LLM API 连不上(UnresolvedAddressException)
```

后端监听 `http://localhost:8080`。启动含数据热身(采集/衍生板块),**约 30–40s** 才就绪；看到日志 `Freeway Agent started on http://localhost:8080` 即可。
banner 里 `LLM: enabled/disabled` 表示是否检测到 LLM key。

### 5. 启动前端(后台 + 日志)

```bash
cd freeway-agent-frontend && npm install --no-fund --no-audit \
  && nohup npm run dev > /tmp/fa-frontend.log 2>&1 &
```

Vite 输出 `Local: http://localhost:3000/`（端口被占会自动 +1）。前端经 **Vite 代理** `/api → http://localhost:8080`（见 `vite.config`，`stores/market.ts` 用相对 `/api`）。

### 6. 验证联调

```bash
curl -s http://localhost:8080/healthz                       # → {"status":"ok"}
curl -s -o /dev/null -w "%{http_code}\n" http://localhost:3000/   # → 200
curl -s http://localhost:8080/api/analysis/health           # LLM/诊断就绪状态
```

### 7. 停止

```bash
for port in 8080 3000 3001 3002; do fuser -k ${port}/tcp 2>/dev/null; done
```

## 注意事项

- **LLM key**：设 `DEEPSEEK_API_KEY` 或 `LLM_API_KEY`（env / `-D` / `~/.freeway-agent/config.json`）以启用诊断/聊天；未设时 banner 显示 `LLM: disabled`，chat/diagnosis 返回 503。完整配置项见 `docs/configuration.md`。
- `~/.m2/settings.xml` 已配置 Sonatype snapshots 仓库，`-U` 可自动拉取框架最新 snapshot。
- 数据源(东财 push2.* / mootdx)偶发抓取失败,warmup 日志会有 WARN(BufferUnderflow / header parser 等),不影响启动——属已知的外部数据源抖动。
