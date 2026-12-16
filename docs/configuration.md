# free-harness 配置说明

> 本文档由源码核对生成(`@Symbol` 注解、`AppConfigLoader` 级联、框架级联与 HttpModule)。
> 配置架构见文末「配置提供机制」。

## 快速开始

**零配置即可启动**——不设任何项也能起服务;只是 LLM 相关功能(诊断/聊天)会被禁用。

唯一「实质必需」项是一把 LLM key。最小可用启动:

```bash
export DEEPSEEK_API_KEY=sk-xxxx      # 或 LLM_API_KEY，二选一
cd free-harness-app && jeno run
```

启动 banner 打印 `LLM: enabled` 即表示 key 已被识别。其余配置项均有默认值,按需覆盖。

---

## 配置项清单

### 1. LLM(诊断 / 聊天核心)

| 配置项 | 作用 | 默认 | 必需性 |
|---|---|---|---|
| `LLM_API_KEY` | LLM API key | 空 | **诊断/聊天必需**(否则 `LLM: disabled`,chat 返回 503) |
| `DEEPSEEK_API_KEY` | `LLM_API_KEY` 的回退别名 | 空 | 与上者二选一 |
| `LLM_BASE_URL` | LLM 网关地址（任意 OpenAI Chat Completions 兼容端点） | `https://api.deepseek.com/v1` | 可选 |
| `LLM_PROVIDER` | 供应商 id（deepseek/openai/moonshot/zhipu/qwen/siliconflow/openrouter/mimo/ollama/custom） | 按 baseUrl 推断 | 可选 |
| `LLM_FAST_MODEL` | 分析师用快模型 | `deepseek-v4-flash` | 可选 |
| `LLM_DEEP_MODEL` | manager/plan/PM 用深模型 | `deepseek-v4-pro` | 可选 |
| `LLM_THINKING_MODEL` | thinking 档模型（缺省沿用 deep） | 空 | 可选 |
| `LLM_THINKING_MODE` | thinking 参数：`auto`/`on`/`off`（auto 仅 DeepSeek/MiMo 开启） | `auto` | 可选 |
| `LLM_FAST_TEMPERATURE` | 分析师/辩论采样温度 (越高越发散, 辩论对抗性越强) | `0.4` | 可选 |
| `LLM_FAST_MAX_TOKENS` | 分析师/辩论输出上限 (含推理 token; 过低会截断成非法 JSON) | `16384` | 可选 |
| `LLM_DEEP_MAX_TOKENS` | plan/observer/catalyst 等深模型输出上限 | `16384` | 可选 |
| `LLM_THINKING_MAX_TOKENS` | PM 最终决策输出上限 (thinking 模式推理耗 token) | `32768` | 可选 |

> **运行时可改**：WebUI `/setup` 或 TUI `/setup` 走供应商向导（供应商 → Base URL → Key →
> 模型探测/选择 → 真实 chat 校验）。保存即热生效并合并写入当前配置（`config.toml` 优先，
> 回退 `config.json`；原子写，权限 600）。key、baseUrl、三档模型与 thinking 模式都即时生效，
> 不再需要重启。接口：`GET/POST /api/setup/llm`、`GET /api/setup/providers`、
> `POST /api/setup/models`（用未保存的 key/baseUrl 探测模型）、`POST /api/setup/test`。

### 1.5 并发 / 限流 / 会话(可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `LLM_MAX_CONCURRENCY` | LLM 进程级并发闸门 | `4` |
| `ratelimit.emMinIntervalMs` / `ratelimit.emMaxJitterMs` | 东财请求最小间隔与抖动上限 | 代码默认 |
| `ratelimit.tencentMinIntervalMs` / `ratelimit.tencentMaxJitterMs` | 腾讯请求最小间隔与抖动上限 | 代码默认 |
| `chat.session.persist` | 对话会话是否落盘 `sessions/` | `true` |
| `chat.loop.enabled` | 会话 Loop 后台 15s tick 开关；关闭后仍可用 `loop_*` 管理任务 | `true` |
| `goal.auto.enabled` | 目标自动推进后台 15s tick 开关；关闭后仍可用 `goal_auto` 写策略（不执行） | `true` |
| `goal.validator.enabled` | 目标达成验证器总开关（默认关闭）；关闭时 `goal_validate(enabled=true)` 报错、achieved 不验证 | `false` |
| `goal.validator.root` | 验证根目录；`cwd` 必须在其内部 | 空（= `user.dir`） |
| `goal.validator.concurrency` | 验证并发槽位（全局 Semaphore） | `1` |
| `network.egress.mode` | 不可信出口（web_fetch/远程 MCP）策略：`public` 或 `allowlist` | `public` |
| `network.egress.allow` | allowlist 模式允许的 host（逗号分隔，支持 `*.domain`） | 空 |
| `HEARTBEAT_INTERVAL_MINUTES` | 心跳盘中节拍间隔（分钟），`@Symbol` 注入 | `30` |
| `backtest.job.keep` | 回测 job 内存保留条数 | 代码默认 |
| `TOOL_DEGRADED_ALERT_PCT` | 每日 22:00 工具健康巡检：单工具降级率告警阈值（%），且样本数需 ≥ `TOOL_DEGRADED_ALERT_MIN_CALLS` | `10` |
| `TOOL_DEGRADED_ALERT_MIN_CALLS` | 触发降级告警的最小显式调用数（legacy 不计） | `20` |
| `collect.backfill.intervalMs` | 深补每请求间隔（窗口循环 + 探针共用），钳 500–10000 | `2000` |
| `collect.backfill.chunkSize` | 深补每片代码数（片间休息） | `1000` |
| `collect.backfill.chunkRestMs` | 片间休息（分段可取消） | `300000` |
| `collect.backfill.nightOnly` | 仅 22:00–07:00（CN）推进，白天 `pausedUntil` 到下一个 22:00 | `false` |
| `collect.backfill.tencentRetryAfterMs` | 腾讯连续限流后粘性改用东财的时长（钳 60s–2h；试探失败顺延加倍） | `1800000` |
| `collect.tencent.disabled` | 跳过腾讯（深补改走东财备源；也用于验证非首选源） | `false` |
| `collect.tencent.minIntervalMs` | 腾讯全局限速的**基础间隔**（钳 200–5000）；显式配置才覆盖限流器（未配置沿用 `ratelimit.tencentMinIntervalMs`）。恢复期用 `-Dcollect.tencent.minIntervalMs=1000` 以 1 req/s 慢速补齐，避免把唯一可用入口打到 501 | `500` |
| `collect.backfill.source` | 强制深补源：`tencent`/`eastmoney`/`tickflow`（空=按优先级自动） | 空 |
| `collect.eastmoney.banWindowMs` | 东财（`source=eastmoney`）封禁恢复窗口，按 `(source, op)` 分槽、只作用于被记录失败的 op；钳 1 分钟–24 小时，到期重探仍失败 → 6h→12h→24h 顺延。2026-11-21 实测阻断为**单接口签名级**（`kline/get`、行业 `clist?fs=m:90+t:2` 被封；同 host 其它接口正常） | `21600000`（6h） |
| `TICKFLOW_API_KEY` | TickFlow 深源密钥。优先读 `DataLayout.configJson()`（legacy `~/.free-harness/config.json` / 新装 XDG 配置目录，600 权限），env/sysprop 兜底；**任何日志不输出** | 空（无 key 时 TickFlow 不可用） |
| `minute.store.enabled` | 分钟线文件存储开关（`$DATA/store/minute`）；关闭时不读不写不建目录。分钟线只用于事后校验/诊断佐证，不影响回测 | `true` |

### 2. 诊断行为(全可选,有默认)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `DIAGNOSIS_DEBATE_COMPRESS` | 辩论压缩开关(也可写 config.json 嵌套 `diagnosis.debateCompress`) | `false` |
| `DIAGNOSIS_DEBATE_ROUNDS` | 多空辩论轮数 (0-4；0=辩论与中立裁判整段关闭，图中已定义全部轮次并按此路由；observer/风险轮不受影响) | `0` |
| `DIAGNOSIS_TOKEN_BUDGET` | 单次诊断 token 预算上限（0=不限；超限终止当前 run 不落缓存。agent 模式必设） | `0` |
| `DIAGNOSIS_MODE`（仅 `-D`/环境变量生效——裸 sysprop 读取，不经 config.json/application.*） | 诊股模式：`light`/`full`（固定 DAG）/ `agent`（自由循环 opt-in——manager 节点切 TaskContract 驱动 + maxTurns=8；DAG 骨架仍跑） | `light` |
| `WEB_TOOLS_ENABLED` | web_search/web_fetch 工具总开关。**三态**：显式 `true`/`false` 优先（尊重已有实例的显式意图，如显式 `false` 不会被配 key 覆盖）；**从没设过** → 跟随是否有 `SEARCH_API_KEY`：有 key = 开、无 key = 关。`GET /api/setup` 的 `webTools.source` 回 `explicit`（显式）/ `auto-key`（跟随 key） | 未设置（跟随 key） |
| `WEB_SEARCH_BACKENDS` | 搜索后端链（逗号序）：`deepseek`,`ddg`，凭据缺失自动跳过 | `deepseek,ddg` |
| `WEB_AUTHORITATIVE_DOMAINS` | 权威站点白名单（逗号分隔；后缀匹配，命中标注 `[权威站点]`） | 部委/交易所/巨潮/中登/指数公司（见代码默认表） |
| `SEARCH_API_BASE` | DeepSeek search/fetch 端点（与 LLM_BASE_URL 解耦——网关可能不代理） | `https://api.deepseek.com` |
| `SEARCH_API_KEY` | search/fetch 专用 key。**不回退** `LLM_API_KEY`（搜索端点与 LLM 网关不是同一个服务，拿网关 key 打必然 401）；没配 → deepseek 后端跳过，只剩 ddg | 空 |
| `MCP_ENABLED` | MCP 外部工具总开关 | `true` |
| `MCP_CONFIG_FILE` | mcp.json 路径（空=缺省 `DataLayout.mcpJson()`：legacy `~/.free-harness/mcp.json` / 新装 XDG 配置目录） | 空 |
| `MCP_SERVERS` | 内联 MCP 配置 JSON（容器化部署；非空则忽略文件） | 空 |
| `MCP_MAX_TOOLS` | MCP 工具数安全天花板（防失控；细粒度降级自动进行） | `200` |
| `MCP_APPROVAL` | MCP 外部工具审批：`ask`（缺省，fail-closed，全部待审批）/ `allow`（显式放行只读与写入） | `ask` |
| `freeway.data.universe.autoseed`（sysprop-only） | 启动时按 90% 覆盖率自愈采集域 universe（只增不删） | `true` |
| `freeway.data.firstboot.skip`（sysprop-only） | 跳过首次启动自举（空库自动补基本面/新闻/资金流/公告） | `false` |
| `MEMORY_MAX_ENTRIES` | 记忆最大条目数 | `50` |
| `AGENT_INVEST_STYLE` | 默认投资风格:`value` / `garp` / `momentum` / `quant` | `value` |

> **多空辩论轮数可配置** (`DIAGNOSIS_DEBATE_ROUNDS`, 0-4, 默认 0=关闭): 图中定义了
> `bull_0..bull_3`/`bear_0..bear_3` 全部轮次, 每轮以 `debate_rounds>=N` 条件路由,
> 配置值决定链条从哪一轮退出到中立裁判; 0 时辩论与裁判整段跳过 (observer/风险轮不受影响)。超出范围会被 clamp 到 0-4。
>
> **风险辩论轮数不可配置** — 固化在图中, 由 `PipelineContract.RISK_ROUNDS`(2) 镜像;
> 启动时校验图与常量一致, 不一致直接 fail-fast。
>
> **MCP 外部工具** (`~/.free-harness/mcp.json`): 三种配置形态都接受 — 裸数组、
> `{"servers":[...]}`、Claude Desktop 风格 `{"mcpServers":{"name":{...}}}`。
> 传输类型别名 `stdio`/`local` → STDIO, `sse` → SSE, `streamable`/`http`/`remote` → STREAMABLE。
> 工具以 `mcp_<server>_<tool>` 进 LLM 工具面（名称规范化：大写/连字符/点转下划线，超长截断），
> 调用时仍用 server 原始工具名。文件缺失/损坏 = 零工具面 + 告警，不阻塞启动。
> 工具发现走后台虚拟线程（`tools()` 最多等 2s 即返回当前快照），挂掉的 server 不拖慢启动。
> 改完配置 `POST /api/tools/mcp/reload` 热重载；`GET /api/tools` 看 agent 实见工具，
> `GET /api/tools/mcp/status` 看连接状态与每 server 工具数。
>
> **AI 自举配置**（soloncode ManagerTalent 思路）：`POST /api/tools/mcp/servers`
> （body = server 定义，name 必填）运行时新增/同名覆盖并持久化到 mcp.json + 热重载；
> `DELETE /api/tools/mcp/servers/{name}` 移除。`MCP_SERVERS` 内联模式下拒绝写（只读）。
>
> **四阶段降级**（solon-ai McpGatewayTalent）：工具数 ≤24 全量平铺完整 schema；
> 25-100 桩 schema + `mcp_tool_detail` 取回定义；>100 只暴露 `mcp_search_tools` +
> `mcp_call_tool` 两代理——工具再多不撑爆 LLM 工具列表，也不静默丢工具。
>
> **数据库自举（发布包首次启动）**：建表与迁移全自动，无需任何手工步骤。此外两条
> 数据自愈：① **universe 自举** — 启动时若采集域覆盖率 <90%（含空表，以及老版本
> 迁移残留的个位数条目），用股票索引全量补齐，只增不删；② **首次自举** — `fin_data`
> 行数 <1000 时后台回填 `fundamentals/news/fundflow/announcements` 四个阶段，与 K 线
> 采集并行（走东财，与腾讯/百度不同源不同限流器）。进度看
> `GET /api/data/backfill/progress`。**没有这两条，全新部署的批量评分恒为 0 只**——
> 评分榜与诊断面都是空的，而回填接口藏在文档里没人会在第一次打开页面时去点。
> K 线本身由既有 `data.warmup` 后台线程按陈旧度补齐，无需额外触发。

### 2.5 TUI 偏好(可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `TUI_TRACE_EXPANDED` | 工具调用/结果是否实时展开；`false` = 折叠，只在轮末打一行摘要 | `false` |

TUI 里 `/trace on|off` 会写回当前配置文件（`config.toml` 优先），下次启动自动记住；
`/trace` 查看上一轮工具调用、结果与耗时。

输入与排版：`Ctrl-J` 换行、`Enter` 发送；多行输入随内容增高，超出终端高度时由 JLine
随光标滚动。Markdown 表格按终端宽度收缩并自动折行（竖线保持对齐，CJK 按 2 列计宽），
长正文按显示宽度软换行、列表续行悬挂缩进，代码块不折行。

### 3. 可选增强 / 通知

| 配置项 | 作用 | 默认 |
|---|---|---|
| `HITHINK_FINANCE_API_KEY` | 同花顺金融数据服务 Key(缺省则 hithink 源禁用,诊断自动回退东财) | 空 |
| `SLACK_WEBHOOK_URL` | Slack Incoming Webhook（可选，与企微双通道；未配置跳过） | 空 |
| `NOTIFY_WEBHOOK_URL` | 企业微信机器人通知 URL | 空 |
| `hithink.apiKey` | 同上,config.json 内嵌写法 | 空 |
| `ratelimit.hithinkMinIntervalMs` | hithink 最小请求间隔(官方配额对突发敏感,默认偏保守) | `2000` |
| `ratelimit.hithinkMaxJitterMs` | hithink 抖动上限 | `300` |

### 3.5 首启引导（bootstrap.*，可选）

| 配置项 | 作用 | 默认 |
|---|---|---|
| `bootstrap.defaultWatchlist` | 首次启动预置自选（逗号分隔 6 位代码；非法/未知过滤，全无效回退默认） | 内置 10 只 |
| `bootstrap.background.enabled` | 后台全量补数开关。**默认关闭**：不在用户没要求时占满单飞回填与上游配额；需要时用 `backfill_data {all:true}` 或显式设为 `true` | `false` |
| `bootstrap.background.delaySeconds` | 进入主界面后延迟启动秒数（0–3600） | `90` |
| `bootstrap.background.depthYears` | 后台补数历史深度（1–20 年）；不配则跟随 `collect.historyYears` | 跟随 `collect.historyYears`（3） |
| `bootstrap.background.cooldownSeconds` | 用户触发补数后的让路冷却（1–600 秒） | `15` |

### 3.6 采集窗口与地板（collect.*，可选）

两处深度采集（准备页快速模式、后台全量）共用同一窗口口径。调度器启动自愈只补新鲜度
（`stock_info`/`news`/`fundflow` 走 `resume()`），**不参与深度窗口**：套 3 年窗口会在升级后
把全市场重拉一遍。

| 配置项 | 作用 | 默认 |
|---|---|---|
| `collect.historyYears` | 默认采集窗口年数（1–10）。起点 = `LocalDate.of(今年 - N, 1, 1)`，**年初对齐**（年内任一天启动得到同一日期） | `3` |
| `collect.kline.earliest` | 日线历史**地板**。请求起点早于地板 → 明确拒绝（`/api/data/backfill?since=` 返回 400、agent 工具返回错误），**不静默钳制** | `2015-01-01` |

优先级：显式请求的 `since` / `sinceYears` > 已持久化的 `sinceDate`（同任务续跑不改口径）> 默认窗口。
地板同时是内部增量拉取的起点（`DataCollector.klineHistorySince()`）。

### 4. HTTP 服务(框架,可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.http.server.port` | 监听端口 | `0`（随机；实际端口写入 `runtime/http.port`） |
| `freeway.http.server.host` | 监听地址 | `127.0.0.1` |
| `HARNESS_ADMIN_TOKEN` | 管理端点 token：配置后**非 loopback** 来源访问 `/api/admin/**`、MCP server 管理端点、boot 写入口（`POST /api/boot/{start,defer,skip-stock}`）以及整组 `/api/chat/**`（对话/审批/会话写入）必须带 `Authorization: Bearer <token>`；loopback 来源免 token（保证本机 Web UI 可用）。`GET /api/boot/status` 只读，不校验 | 空（不校验） |

> **绑定安全（A16）**：默认只绑 loopback。改 `freeway.http.server.host` 到非 loopback
> 时启动会打 WARN；未配置 `HARNESS_ADMIN_TOKEN` 时该告警会明确提示管理端点已对局域网开放。
> **管理写入口清单**：`/api/admin/**`、MCP server 管理端点、`POST /api/boot/{start,defer,skip-stock}`
> （触发全市场采集 / 改自选 / 跳过股票），以及 `/api/chat/**`（对话、审批、会话删除/截断；
> 未认证 chat 可驱动 auto 会话执行写工具）。`GET /api/boot/status` 只读，不在其列。
> 直接暴露到局域网时 Web/TUI 不会自动携带 Bearer；请用带鉴权的 loopback 反向代理，
> 或使用带 `Authorization` 的 API/TUI（TUI 会读取 `HARNESS_ADMIN_TOKEN`）。
> 反代在 loopback 上转发远程流量时会被当作本机（trust-loopback-proxy）——这种部署需在反代层鉴权。

### 4.1 数据层 HTTP 传输(统一门面,可选)

数据抓取客户端共享单例 `HttpClientFacade`(`com.jujin.harness.market.http`),连接超时与重试统一配置:

| 配置项 | 作用 | 默认 |
|---|---|---|
| `http.connectTimeoutSec` | 共享 HttpClient 连接超时(秒) | `10` |
| `http.maxAttempts` | 每次请求最多尝试次数(1=不重试) | `2` |
| `http.retryBackoffMs` | 重试间隔(毫秒,仅对传输失败重试) | `500` |

> per-call 的**读超时**挂在各请求的 `HttpRequest.timeout(...)` 上,不由此处控制。`LlmClient`(analyst)与 CLI 自带独立 HttpClient,不走此网关。

### 4.2 数据目录(环境变量)

> 完整解析顺序、两种布局的实际目录树、以及「当前用的是哪种」的确认方法，见 `STORAGE.md` §「XDG 布局与老用户兼容」。本节只列环境变量与优先级速查。

数据目录不走 `config.json`,由 `DataLayout` 在启动时探查一次并定死(`System.getenv` 与同名系统属性均可)。两层所有权:

| 变量 | 作用 | 默认 |
|---|---|---|
| `HARNESS_DATA_DIR` | 用户级数据根(账户/会话/诊断/输出/持久运行态) | `~/.free-harness` |
| `HARNESS_APP_DIR` | app 级(公共)数据目录**强制覆盖**,压过下面的一切探查；`-Dharness.app.dir` 优先于该 env | 不设 |
| `HARNESS_RUNTIME_DIR` | **易失目录**(`http.port`/`app.pid`)强制覆盖;不可写 → 启动失败 | 见下 |

XDG 布局(新装默认走 XDG;检测到 `~/.free-harness` 的老用户沿用旧布局):

**用户数据根**,按顺序命中即停:

1. `HARNESS_DATA_DIR` / `harness.data.dir`(显式意图,永远最高)
2. `~/.free-harness` 存在且是目录(老用户,布局保持不变)
3. `${XDG_DATA_HOME:-$HOME/.local/share}/free-harness`(新装)

**legacy 检测优先于"环境里恰好有 XDG_DATA_HOME"**:桌面发行版常导出这类变量,若按 XDG
优先,老用户一升级就被指向空目录(看起来像数据全丢),而 2GB 行情库不会自己搬过去。
只有显式 `HARNESS_DATA_DIR` 能盖过 legacy 检测;显式设置时 config/logs 也跟随该数据根。

| 用途 | 1. 显式覆盖(永远最高) | 2. legacy(老用户) | 3. 新装(xdg) |
|---|---|---|---|
| 用户数据根 | `HARNESS_DATA_DIR`/`harness.data.dir` | `~/.free-harness` | `${XDG_DATA_HOME:-$HOME/.local/share}/free-harness` |
| config(`config.toml` 优先 / `config.json`、`mcp.json`) | `HARNESS_CONFIG_DIR`/`harness.config.dir` | 用户数据根 | `${XDG_CONFIG_HOME:-$HOME/.config}/free-harness` |
| logs | `HARNESS_LOG_DIR`/`harness.log.dir` | `<用户数据根>/logs` | `${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs` |
| 易失 `http.port`/`app.pid` | `HARNESS_RUNTIME_DIR`/`harness.runtime.dir` | `<用户数据根>/runtime` | `$XDG_RUNTIME_DIR/free-harness`(0700) → 回落 `<用户数据根>/runtime` |

**"显式 > legacy > XDG"**:legacy 模式下环境里被动导出的 `XDG_CONFIG_HOME`/`XDG_STATE_HOME`
**一律忽略**(否则老用户的 config 被引到 `~/.config/free-harness` 而 key 在 `~/.free-harness`,
看起来像"API key 丢了");单独挪 config/logs 用新变量 `HARNESS_CONFIG_DIR`/`HARNESS_LOG_DIR`。
新装(xdg)无既有数据会被孤立,仍按规范认 XDG 变量。

`XDG_RUNTIME_DIR` 只认**已存在且可写**的目录(cron/ssh 下通常没有 → 回落到
`<用户数据根>/runtime`,与旧行为一致)。`bin/free.sh` 镜像同一套解析(含 `last-launch`
指针与日志路径),设了 `XDG_RUNTIME_DIR` 后 `free.sh --stop` 仍能正确找到实例。

启动 banner 会打印最终落点与来源(`data: app=… | user=… | source=…`,source ∈
`override|install|home-pool|first-run-install|first-run-home`),并另起一行打印布局模式:
`数据布局: legacy(检测到 …，沿用旧布局)` / `数据布局: xdg(新装，data=… config=… state=…)`。
`GET /api/boot/status` 的 `layout` 字段同口径,另带 `mode`(`legacy|xdg`)、
`ephemeralDir`/`ephemeralSource`(∈ `override|xdg-runtime|runtime-fallback`)、
`configDir`/`logsDir`,可用于确认命中了哪一级、port/pid 落在哪。

### 5. 日志

**机制**:SLF4J → **JUL(java.util.logging)**(非 Logback)。基础配置在 `free-harness-app/src/main/resources/logging.properties`,由框架 `JULEnhancer` 在启动早期加载(装 `JULConsoleFormatter`,并按需加文件 Handler)。SLF4J→JUL 级别映射:`TRACE→FINEST`、`DEBUG→FINE`、`INFO→INFO`、`WARN→WARNING`、`ERROR→SEVERE`。

**默认级别**(`logging.properties`,按包):

| Logger | 级别 |
|---|---|
| 根 `.level` | `INFO` |
| `com.jujin.freeway`(框架) | `WARNING` |
| `com.jujin.harness`(含 data/analysis/backtest…) | `INFO` |

**改级别**:JUL 不认 `-Dlog.level`。两种方式——① 改 `logging.properties`;② `-Djava.util.logging.config.file=<自定义.properties>` 完全接管。用 JUL 级别名(`FINE`=DEBUG)。例:看回测里被拒委托(涨停/跌停/T+1,`LOG.debug`)需把 backtest 调到 FINE:
```properties
com.jujin.harness.backtest.level = FINE
```

**文件日志与轮转**(系统属性):

| 配置项 | 作用 | 默认 |
|---|---|---|
| `-Dfreeway.log.file=<path>` | 启用文件日志(`=auto` → `logs/<app.name 或 freeway>.log`) | 关(仅控制台) |
| `-Dfreeway.log.file.max-size=<bytes>` | 单文件轮转大小 | `104857600`(100 MB) |
| `-Dfreeway.log.file.max-history=<n>` | 保留历史文件数 | `30` |
| `-Dfreeway.log.file.compress=<bool>` | 轮转文件 gzip | `true` |

**格式**:`-Dfreeway.log.format=simple`(或 env `FREEWAY_LOG_FORMAT=simple`)→ 用 JUL 默认 SimpleFormatter 取代 Freeway 自带格式;其它值忽略并告警。

## 提供方式与优先级

所有配置由 **应用入口 `AppConfigLoader` 装配进 `AppConfig`,各层经 `@Symbol` 消费**。
读取统一走容器的符号链(`SymbolSource`),`AppConfig` 申报各 tier 的 `SymbolProvider` 及其 `order()`,
链按 `order()` 升序取第一个非空值。

提供渠道(order 低 → 高,即优先级 **高 → 低**):

| order | tier | 来源 |
|---|---|---|
| 0 | 启动参数 | 框架级启动参数 `--key=value`（main args 直通，无子命令） |
| 5 | 系统属性 | JVM `-D`(容器内置,对任意键直接生效,如 `-DLLM_FAST_MODEL=…`) |
| 10 | 环境变量 | `FREEWAY_` 前缀映射进 `freeway.*` 命名空间(如 `FREEWAY_HTTP_SERVER_PORT` → `freeway.http.server.port`) |
| 15 | 应用补全 | `LLM_API_KEY` / `NOTIFY_WEBHOOK_URL` 经 `ConfigBootstrap` 全级联解析(含 `DEEPSEEK_API_KEY` 回退) |
| 20 | 配置文件 | `application.*`(classpath → 工作目录 → profile 变体,热重载) |
| 30 | 应用配置 | `DataLayout.configDir()` 下 `config.toml`（优先）或 `config.json`（legacy `~/.free-harness` / 新装 XDG，嵌套扁平 + `UPPER_SNAKE` 别名，最低层） |

此外:

- **裸 `-D` 系统属性**对全部键直接生效(链内置系统属性层);**裸环境变量**只对 API key 补全类
  (`LLM_API_KEY` / `NOTIFY_WEBHOOK_URL`,经 `ConfigBootstrap` 折入)生效——框架 env 层无裸 env 回退,
  其余键请走 `-D`、`FREEWAY_*`(仅 `freeway.*` 命名空间)、`application.*` 或 `config.json`。
- **API key 补全层**(`LLM_API_KEY` / `NOTIFY_WEBHOOK_URL`)额外支持 `FREEWAY_` 前缀变体;
  且 `LLM_API_KEY` 缺省时自动回退到 `DEEPSEEK_API_KEY`。
  完整级联:`sysprop → FREEWAY_sysprop → env → FREEWAY_env → config.toml/config.json`。
  `config.toml` 存在时优先于 `config.json`；两者同时存在会告警并只读 TOML，避免“改了不生效”。
  `/setup` 写回会重排 TOML（注释不保留）；想保留手写注释时，改完文件让运行中的进程热加载即可，不必走 `/setup`。
  (`HITHINK_FINANCE_API_KEY` 由 `HiThinkClient` 自行解析 `sysprop → env → hithink.apiKey`,不经补全层。)
- **`config.json`** 支持嵌套对象:会被递归扁平化并生成 `UPPER_SNAKE` 别名
  (如 `{"diagnosis":{"debateCompress":true}}` → 键 `diagnosis.debateCompress` 与 `DIAGNOSIS_DEBATE_COMPRESS`)。

### 环境变量示例

```bash
export LLM_API_KEY=sk-xxxx
export NOTIFY_WEBHOOK_URL=https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx
# 其余配置（含模型名/路径）请写 config.toml/config.json，或 JVM -D 传入：
#   java -DLLM_DEEP_MODEL=deepseek-v4-pro ...
# 裸环境变量仅 LLM_API_KEY / DEEPSEEK_API_KEY / SEARCH_API_KEY / NOTIFY_WEBHOOK_URL 等补全类生效。
```

### `~/.free-harness/config.json` 示例

```json
{
  "LLM_API_KEY": "sk-xxxx",
  "LLM_BASE_URL": "https://api.deepseek.com/v1",
  "LLM_FAST_MODEL": "deepseek-v4-flash",
  "LLM_DEEP_MODEL": "deepseek-v4-pro",
  "AGENT_INVEST_STYLE": "value",
  "MEMORY_MAX_ENTRIES": 50,
  "hithink": {
    "apiKey": "sk-fuyao-xxxx"
  },
  "ratelimit": {
    "hithinkMinIntervalMs": 2000
  },
  "NOTIFY_WEBHOOK_URL": "",
  "diagnosis": {
    "debateRounds": 3,
    // "riskRounds": 2 — 该键不生效：risk rounds 是常量 PipelineContract.RISK_ROUNDS=2
    "debateCompress": false
  }
}
```

---

## 配置提供机制(架构)

free-harness 是建立在 Freeway 之上的单一应用,**应用入口即配置提供者**:

- `app/AppConfigLoader.java`(在 `AgentApp.main` 经 `.config(...)` 装配)是唯一 provider,实现 `AppConfig`:
  委托框架级联(application.* → profiles → `FREEWAY_*` env → CLI),再向符号链补挂两层
  `SymbolProvider` —— API key 补全层(order 15,env 与文件层之间)+ `config.json` 层
  (order 30,嵌套扁平 + `UPPER_SNAKE` 别名)。
- 各层通过 `@Symbol`/注入从容器消费配置,**不 import 任何配置类**。
- 解析级联封装在 `app/ConfigBootstrap.java`,供补全层与少数「容器启动前」的门控使用
  (`AppModule` / `DiagnosisModule` / `AgentApp` 判断 LLM key 是否就绪)。

> 历史上的 `ConfigStore`(data-store)与 `Config`(app)已移除;配置权威统一收归 app 入口。

## 系统属性级键（sysprop-only，非本表 @Symbol 链）

以下键族走裸 `System.getProperty`/`Boolean.getBoolean`，仅 `-D` 或环境变量生效，
**不经 config.json / application.***。标定旋钮细节见 AGENTS.md"价值策略标定"段：

- `value.*`（约 22 个标定/实验旋钮：entryValueMin/entryFundMin/valuationMin/entryPct/
  entryPctFloor/gateDeclineQuarters/class{On,Cheap,Div,PsMax,Roe}/brick*/ddGuard*/ddRecover/model/noTrailing）
- `aigu.*`（firstEntryPct/holdCount/maxSlots；`aigu.framework.mode=calibrated|framework|theory|calibrated-pressure`
  选择艾古框架预设，默认 calibrated（`calibrated-pressure` 仅供诊断/研究：calibrated 规则
  + 250 日抛压图，不产生否决/离场；`aigu_diagnose` 也可直接传该 preset）；`aigu.diag=true` 输出广度/候选否决直方图；
  `aigu.weight.chipProfit` / `aigu.weight.overheadPressure` 覆盖评分因子权重；
  `aigu.ets.rankWeight` / `aigu.ets.confidenceWeight` 覆盖入场时机评分（ETS）的排名分/置信度
  权重，默认 0.4 / 0.6，不做归一化，每次评估现读；`aigu.phase2.overheadCaution=true`
  启用弱市档（regime ≤ `aigu.phase2.weakRegimeMax` 或 timing < `aigu.phase2.weakTimingBelow`，
  默认 1 / 50：弱市只把上方抛压当黄牌，强市保持 calibrated；实测无杠杆，默认关闭）；
  `aigu.entry.weakTimingHalfBelow`（弱择时首仓减半阈值，默认 0=关闭；设为 50 时
  决策日 timing<50 的首仓减半；timing<40 本来就被市况门控拦下）；
  `aigu.regime0.risk`（弱市持仓风控，默认 false；开启后 regime=0 时按
  `aigu.regime0.trailPct`(0.05) 收紧移动止盈、`aigu.regime0.timeStopDays`(20) +
  `aigu.regime0.profitFloor`(0.03) 提前离场）；
  `aigu.riskbudget.enabled`（组合回撤风险预算，默认 **false**；开启后按
  `aigu.riskbudget.warnDrawdown`(0.06)/`severeDrawdown`(0.12) 对新仓乘
  `warnScale`(0.5)/`severeScale`(0.25)，只缩仓位不改入场/出场——实测负结果，
  默认关闭，见 docs/aigu-framework.md §9.2.6）
- `aigu2.*`（框架原生研究策略，插件 id `aigu2`；`aigu2.holdCount`/
  `aigu2.firstEntryPct`/`aigu2.minConfidence`(默认 0)/`aigu2.ets.rankWeight`(0.4)/
  `aigu2.ets.confidenceWeight`(0.6)；`aigu2.exitVeto=false` 不按出货日/空头逆击
  赶持仓（实测开启会砍右尾）；`aigu2.riskbudget.*` 同 `aigu.riskbudget.*`，
  默认关闭。最终配置与基线持平、未晋级，见 docs/aigu-framework.md §9.2.7）
- `factor.panel.enabled`（因子面板开关，默认 **true**；设为 false 回旧路径。数据修订号文件
  `runtime/factor-panel.revision`，深补 K 线/财报、数据包导入、复权因子重写时自动递增，
  `POST /api/admin/factor-panel/invalidate` 可手工递增；修订号每次读写现读，立即生效。
  面板只覆盖已收盘的历史交易日，当日与未来日期一律实时计算）
- `factor.panel.maxBytes`（面板当前修订的总占用上限，默认 5GB；`0` 关闭按大小裁剪。
  启动与每日 `cleanup` 任务会删除旧公式版本/旧修订目录，并按日期最旧优先裁剪；
  回测/采集运行中自动跳过，被裁日期下次回测按需重建）
- `collect.sinaFallback`（新浪第二锚点开关）
- `TICKFLOW_API_KEY`（TickFlowClient）
- `freeway.data.catchupOnStart`、`freeway.data.warmup.skip`
- `DIAGNOSIS_MODE`、`freeway.data.universe.autoseed`、`freeway.data.firstboot.skip`（上文已标注）
