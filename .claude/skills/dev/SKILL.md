---
name: dev
description: Start the full freeway-agent dev environment (backend + frontend) with cleanup
---

# Dev: 启动 freeway-agent 前后端联调

## 前置条件

- JDK 25+
- Maven 3.8+
- Node.js (npm)
- 工作目录: `C:\Users\Z13\Projects\freeway-agent`

## 步骤

### 1. 清理环境

```bash
# 杀掉占用 3000-3002, 8080 端口的进程（Java / Node）
for pid in $(netstat -ano | grep -E ':3000|:3001|:3002|:8080' | grep LISTENING | awk '{print $NF}' | sort -u); do
  taskkill //F //PID $pid 2>/dev/null
done

# 清理 H2 数据库锁文件
rm -f "$HOME/.freeway-agent/stockdb.lock.db"
```

### 2. 确保 Freeway 依赖最新

```bash
# 拉取 Freeway 框架最新 snapshot（-U 利用 settings.xml 中配置的 Sonatype snapshots 仓库）
mvn -U dependency:resolve -pl freeway-agent-app -q
```

### 3. 编译 + 打包

```bash
# 全量编译（mvn compile 即可，首次或依赖变更时用 mvn package）
mvn compile -T 1C -q

# 前端 build（可选，dev 模式不需要）
# cd freeway-agent-web && npx vite build
```

### 4. 启动后端

```bash
# 以 shaded uber-jar 方式启动（需先 mvn package 生成 jar）
# 如果只想编译运行:
mvn -pl freeway-agent-app exec:java -Dexec.mainClass=com.jujin.freeway.agent.app.AgentApp &

# 或用 jar 启动:
# java -jar freeway-agent-app/target/freeway-agent.jar &
```

后端启动在 `http://localhost:8080`。验证: `curl http://localhost:8080/healthz` 返回 `{"status":"ok"}`。

### 5. 启动前端

```bash
cd freeway-agent-web && npm run dev &
```

Vite 启动后输出 `Local: http://localhost:3000`（端口被占会自动 +1）。

### 6. 验证联调

```bash
# 后端健康检查
curl -s http://localhost:8080/healthz

# 前端可访问
curl -s -o /dev/null -w "%{http_code}" http://localhost:3000/

# LLM 诊股状态
curl -s http://localhost:8080/api/diagnosis/health
```

## 注意事项

- 所有命令从 `freeway-agent` 根目录执行，不要 cd 进子目录
- 如果 LLM 未启用（`DEEPSEEK_API_KEY` 或 `LLM_API_KEY` 未设置），诊股返回 503
- `~/.m2/settings.xml` 已配置 Sonatype snapshots 仓库，`-U` 可自动拉取最新 snapshot
- 前端 store (`market.ts`) 硬编码 `localhost:8080/api`，不经过 Vite proxy
- 数据库文件在 `~/.freeway-agent/stockdb.mv.db`，锁文件需手动清理
- GPG 签名默认跳过（`-Dgpg.skip=true`），本地开发不需要
