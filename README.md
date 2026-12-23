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

Java 25 + Freeway IoC（jeno 多模块，jeno 0.3.22）· SQLite（WAL）· Vue 3 + Vite 8（Web）· JLine 3（TUI）

模块（9 个）：`free-harness-kernel`（数据布局/原子写/配置/脱敏）· `free-harness-agent`（域无关 agent 框架）·
`free-harness-market`（行情/存储/共享原语）· `free-harness-infra`（web 检索/MCP/长期记忆）·
`free-harness-strategy`（评分/策略插件/因子 DSL）· `free-harness-diagnosis`（LLM 诊断）·
`free-harness-backtest`（回测基座）· `free-harness-app`（入口/HTTP/chat/TUI，按域分 diagnosis/backtest/portfolio/ops）·
`free-harness-testkit`（测试共享 fixture，仅 dev）

## 构建与运行

```bash
# 前置：JDK 25 + jeno 0.3.22（curl -fsSL https://github.com/dzb/jeno-cargo/releases/download/v0.3.22/install.sh | bash）
./build.sh                                    # 冷启动：构建全部模块并发布兄弟模块到 vendor/
jeno build                                    # 日常：workspace 内全模块编译（先 jeno init --ws 一次）
jeno test                                     # 全模块测试（live 集用 HARNESS_LIVE=1 开启）

cd free-harness-app && jeno package --uber    # 前后端一体 uber jar → target/dist/
cd free-harness-app && jeno run               # 启动后端（随机端口，见 ~/.free-harness/runtime/http.port）

./scripts/build-frontend.sh                   # 前端 + 后端一体 jar → dist/bin/free-harness.jar
./scripts/check-structure.sh                  # 结构门禁（CI 同款，检查项见脚本）
dist/bin/free.sh                              # TUI 终端客户端（dist/ 即可直接运行）
```

Windows 上提供同名 `.ps1` 薄封装（与 `.sh` 并存，仅转发参数/退出码到同目录 `.sh`，业务逻辑同一份）：

```powershell
.\build.ps1                                   # 等价 ./build.sh
.\build.ps1 --skip-tests
.\scripts\build-frontend.ps1
.\scripts\check-structure.ps1
.\scripts\test-clean-env.ps1
.\scripts\build-release.ps1 v0.1.15          # 参数透传给 scripts/build-release.sh

# 运行入口（与 dist/bin/*.sh 同目录的薄封装）
$env:HARNESS_DATA_DIR='D:\FH-DATA'           # 可选：指定市场类数据目录（market.db 直接在里面）
.\dist\bin\free.ps1                          # 等价 dist/bin/free.sh（TUI；后端没起自动拉起）
.\dist\bin\free.ps1 web                      # WebUI
.\dist\bin\start.ps1                         # 仅后台启动
.\dist\bin\stop.ps1 status                   # 状态 / 停止
```

前置：安装 Git for Windows（封装会自动查找 `bash.exe`；也可设置 `HARNESS_BASH` 指向 `bash.exe`）。
PowerShell 执行策略拦截时用 `powershell -ExecutionPolicy Bypass -File .\build.ps1` 或 `pwsh -File .\build.ps1`。
Unix/macOS 与 CI 继续直接使用 `.sh` 入口。

开发前端：`cd free-harness-frontend && npm install && npm run dev`（:3000，自动代理到后端端口）。

## 配置

配置目录固定为 `~/.free-harness/`（HOME，与 `DataLayout.configDir()` 同口径，不可配置）：`config.toml`（优先）或 `config.json`。最小可用只需一把 LLM key：

```bash
export LLM_API_KEY=sk-xxxx        # 或 DEEPSEEK_API_KEY
```

其余项（模型、并发、辩论轮数、预算）见 [docs/configuration.md](docs/configuration.md)。

## 数据目录

三段模型，路径由 `DataLayout` 在启动时定死一次：

- **HOME**（用户级，固定 `~/.free-harness/`，per-OS-user，不可配置）：`accounts/`、`sessions/`、`diagnosis/`、
  `profiles/`、`outputs/`、`factors/`、`audit/`、`config.toml`/`config.json`、`logs/`、`runtime/`（含 `http.port`）
- **APP_DIR**（探测，不可配置）：部署态 = jar 安装根（`bin/` 的父目录）；开发态 = 仓库主根
  （git worktree 解析回主仓库根，共用主仓 `data/`）
- **DATA_DIR**（市场类数据目录本体：`market.db` / `experiments.db` / `memory/` / `cache/` / `analytics/`）：
  `HARNESS_DATA_DIR` 显式设置 → 就是该目录本身；未设 → `<APP_DIR>/data`
- 选中的目录**必须可写**，不可写直接启动失败并提示 `HARNESS_DATA_DIR=<可写目录>` 出路
- 旧布局（XDG / 旧 `HARNESS_DATA_DIR` 语义 / 旧 `~/.free-harness/data` 池）由 `LayoutMigration` 启动时一次性收编

数据布局侧唯一可直接覆盖目录的环境变量：`HARNESS_DATA_DIR`（市场类数据目录）；LLM/通知/鉴权等运行配置见配置章节。细则见 [STORAGE.md](STORAGE.md)。

## 文档

| 文件 | 内容 |
|---|---|
| [AGENTS.md](AGENTS.md) | 工程现状：模块、架构、概念模型、包结构、API、存储、约定 |
| [CHANGELOG.md](CHANGELOG.md) | 版本变更史 |
| [STORAGE.md](STORAGE.md) | 数据布局、SQLite schema、缓存格式与生命周期 |
| [docs/](docs/) | 配置参考、数据层设计、策略与回测、aigu 判定标准与参数校准 |


## 本地干净环境测试

```bash
./scripts/test-clean-env.sh
```

Windows PowerShell：`.\scripts\test-clean-env.ps1`（同样支持 `--print-clean-env`）。

脚本在临时 HOME/XDG/TMPDIR 下用 `env -i` 清理 `HARNESS_*`/`FREEWAY_*`/`JENO_*` 等外部注入，
保留工具链与全部 `GITHUB_*`，并透传 `jeno test` 退出码；CI backend job 使用同一命令。
