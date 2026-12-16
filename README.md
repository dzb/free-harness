# free-harness

AI 驱动的 A 股分析平台：LLM 诊股、量化策略评分、组合回测。单机运行，数据全部落在本地
SQLite；行情/财务等外部数据源经限流采集（腾讯/新浪/东财/同花顺），LLM 经网关调用。

> Web 前端与 TUI 终端客户端为并列双入口；HTTP API 面向脚本化调用。

## 能做什么

- **诊股**：7 个角色分析师（技术/基本面/情绪/新闻/政策/解禁/游资）→ 多空辩论 → 风险评审
  → PM 五档决策，产出投资计划、仓位与可观测的失效条件
- **两种诊断形态**：对话诊股走 PM 编排（工具循环，落账本但标记 orchestration=pm-loop，
  不进正式序列）；正式诊断走固定 DAG（可复现，用于批量与回测对照）
- **策略回测**：momentum / value / garp / aigu / aigu2 五个内置策略，组合级回测、权重标定、回测 job 历史
- **批量评分与自选股每日诊断**；账户/持仓/成交；失效条件 → 验证账本 + 自动预警
- **对话**：意图分流 + 工具循环 + 审批恢复（HITL）+ 会话目标（Goal）+ 文档 RAG（上传/网页片段检索）+ 多模态输入（图片/拍照/语音转文字）+ 崩溃可恢复的会话历史 + 完整设置页 + 暗/亮/跟随系统与强调色主题 + 对话/诊断/组合/回测导出 + 全局快捷键 + 跨会话消息搜索，可调用行情、组合、诊断历史、联网检索、MCP

## 技术栈

Java 25 + Freeway IoC（jeno 多模块，jeno 0.3.19）· SQLite（WAL）· Vue 3 + Vite 8（Web）· JLine 3（TUI）

模块（9 个）：`free-harness-kernel`（数据布局/原子写/配置/脱敏）· `free-harness-agent`（域无关 agent 框架）·
`free-harness-market`（行情/存储/共享原语）· `free-harness-infra`（web 检索/MCP/长期记忆）·
`free-harness-strategy`（评分/策略插件/因子 DSL）· `free-harness-diagnosis`（LLM 诊断）·
`free-harness-backtest`（回测基座）· `free-harness-app`（入口/HTTP/chat/TUI，按域分 diagnosis/backtest/portfolio/ops）·
`free-harness-testkit`（测试共享 fixture，仅 dev）

## 构建与运行

```bash
# 前置：JDK 25 + jeno 0.3.19（curl -fsSL https://github.com/dzb/jeno-cargo/releases/download/v0.3.19/install.sh | bash）
./build.sh                                    # 冷启动：构建全部模块并发布兄弟模块到 vendor/
jeno build                                    # 日常：workspace 内全模块编译（先 jeno init --ws 一次）
jeno test                                     # 全模块测试（live 集用 HARNESS_LIVE=1 开启）

cd free-harness-app && jeno package --uber    # 前后端一体 uber jar → target/dist/
cd free-harness-app && jeno run               # 启动后端（随机端口，见 runtime/http.port 或 $XDG_RUNTIME_DIR/free-harness/http.port）

./scripts/build-frontend.sh                   # 前端 + 后端一体 jar → dist/bin/free-harness.jar
./scripts/check-structure.sh                  # 结构门禁（CI 同款，检查项见脚本）
dist/bin/free.sh                              # TUI 终端客户端（dist/ 即可直接运行）
```

开发前端：`cd free-harness-frontend && npm install && npm run dev`（:3000，自动代理到后端端口）。

## 配置

配置目录由 `DataLayout.configDir()` 决定：老用户沿用 `~/.free-harness/`，新装走 XDG（`${XDG_CONFIG_HOME:-~/.config}/free-harness/`）；也可用 `HARNESS_CONFIG_DIR` 显式指定。`config.toml` 优先于 `config.json`。最小可用只需一把 LLM key：

```bash
export LLM_API_KEY=sk-xxxx        # 或 DEEPSEEK_API_KEY
```

其余项（模型、并发、辩论轮数、预算）见 [docs/configuration.md](docs/configuration.md)。

## 数据目录

两层所有权，路径由 `DataLayout` 在启动时定死一次：

- **app 级**（公共，~1.9GB 行情/财务/因子）：按顺序命中即停——`HARNESS_APP_DIR` 显式设置 →
  用它；部署态安装目录 `data/market.db` 已有 → 用它；用户池 `~/.free-harness/data` 已有 →
  用它；两处都没库（首启）→ 安装目录 `data/` 可写就落那里，否则落用户池。
  开发运行（无 jar / `target/` 下）恒落 `~/.free-harness/data`
- 选中的目录**必须可写**，不可写直接启动失败并给出 `chown` / `HARNESS_APP_DIR` 两条出路
- **用户级**（per-OS-user）：数据根 `HARNESS_DATA_DIR`（缺省：老用户 `~/.free-harness/`，新装 XDG
  `${XDG_DATA_HOME:-~/.local/share}/free-harness/`）下的 `accounts/`、`sessions/`、`diagnosis/`、
  `outputs/`；runtime/logs 新装走 XDG（`XDG_RUNTIME_DIR/free-harness`、`XDG_STATE_HOME/free-harness/logs`）

可用环境变量重定向：`HARNESS_DATA_DIR`（用户级数据根，开发态的公共池也跟着它走）、
`HARNESS_APP_DIR`（app 级强制覆盖，压过一切探查）。细则见 [STORAGE.md](STORAGE.md)。

## 文档

| 文件 | 内容 |
|---|---|
| [AGENTS.md](AGENTS.md) | 工程现状：模块、架构、概念模型、包结构、API、存储、约定 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更史 |
| [STORAGE.md](STORAGE.md) | 数据布局、SQLite schema、缓存格式与生命周期 |
| [docs/](docs/) | 配置参考、数据层设计、策略与回测、aigu 判定标准与参数校准 |


## 本地干净环境测试

```bash
env -u HARNESS_APP_DIR -u HARNESS_CONFIG_DIR -u HARNESS_RUNTIME_DIR \
    -u LLM_API_KEY -u DEEPSEEK_API_KEY -u HITHINK_FINANCE_API_KEY \
    -u FREEWAY_DB_URL -u FREEWAY_DB_USERNAME -u FREEWAY_DB_PASSWORD \
    -u FREEWAY_HTTP_SERVER_PORT -u HARNESS_LIVE jeno test
```
