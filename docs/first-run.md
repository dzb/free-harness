# 首次启动：准备页与快速初始化

> 状态：**已实施（2026-11-19）**——后端 `BootstrapService` / `runtime/boot.json` /
> `/api/boot/*` 三端点 / 预置自选 seed / `BackgroundBackfillService`（延迟 + 让路 + 续跑）；
> 前端 `/setup` 准备页 + 全局状态条 `BootStatusBar`。API 前缀 `/api/boot/`。
> 关联：`AGENTS.md`（数据/调度不变量）、`docs/configuration.md`、`STORAGE.md`

## 1. 目标

新装后从「启动」到「可用」的等待过程**可见、可等待、可恢复**：
- 首启进入专门准备页，数据就绪前不进主界面
- 首启只采自选股 × 近 1 年（分钟级），全市场数据进主界面后后台补
- 所有长任务都有进度显示与查询能力，刷新/重启可续

## 2. 流程

```
准备页：服务就绪 → LLM 检测 → 确认自选（预置 10 只） → 快速采集（1 年） → 进主界面
主界面：全局状态条显示后台全量补数进度，不阻塞使用
```

## 3. 就绪硬门禁（满足才进主界面）

- 股票索引（`StockInfoIndex`）与 universe 已就绪
- LLM 已配置（`GET /api/analysis/health` → `llm=configured`）
- 自选股 ≥ 1
- 每只自选：日线覆盖最近 **1 年**（≥120 根且覆盖 sinceDate）；基本面覆盖 sinceDate
  且最近 16 季度含 ≥2 个年度（YoY 增长需要同比两期）
- 基准指数 K 线已就位

**不进门禁**：全市场 K 线/基本面/新闻/资金流/公告、板块快照——这些由后台补，主界面用
「未就绪 / 无数据 / 出错」三态空状态诚实表达。

**门禁强度（2026-11-19 更新）**：App 挂载时未就绪会重定向 `/setup`，但准备页左上角
始终提供「← 返回主界面」（显式逃生口）——返回后刷新会重新判定；正常首启仍以就绪流程为准。

## 4. 预置自选（10 只）

首次启动且 `default` 账户 watchlist 为空时 seed；幂等，不覆盖用户已有自选。
名称从 `StockInfoIndex` 运行时解析，解析不到显示代码——名称不做第二真源。

| 代码 | 名称 | 板块 |
|---|---|---|
| 600519 | 贵州茅台 | 白酒/消费 |
| 601318 | 中国平安 | 保险/金融 |
| 600036 | 招商银行 | 银行 |
| 000333 | 美的集团 | 家电/制造 |
| 002594 | 比亚迪 | 汽车/新能源 |
| 300750 | 宁德时代 | 电池/成长（创业板） |
| 688981 | 中芯国际 | 半导体（科创板） |
| 600276 | 恒瑞医药 | 医药 |
| 601899 | 紫金矿业 | 有色/资源 |
| 600900 | 长江电力 | 公用事业/红利 |

可用配置 `bootstrap.defaultWatchlist`（config.json / 环境变量）覆盖；非法/不存在的代码跳过并告警。

## 5. 快速模式（首启）

复用 `DataBackfillService.backfill(phases, codes, sinceDate)`——已支持按股票列表 + 起始日期，
且同 sinceDate 重启为断点续跑（doneCodes 保留）。

| 阶段 | 范围 | 说明 |
|---|---|---|
| `stock_info` | 全量索引 | 富化行业/概念 |
| `kline_daily` | 近 1 年 | 主采集；≥120 根 |
| `kline_weekly` / `kline_monthly` | 由日线派生 | 单一真源 = 日线 |
| `fundamentals` | 覆盖 sinceDate，≥2 个年度 | YoY 硬规则，不随 1 年缩短 |
| `news` | 近 30 天 | 诊断最小输入 |
| `fundflow` | 近 30 天 | 同上 |
| `announcements` | 近 90 天 | 同上 |

失败容忍：单股失败不阻塞整体（既有连续错误阈值不变）；准备页允许「跳过该股」并标记降级。

### 5.1 与自动全量任务的关系（2026-11-19 修复）

全新库启动时，`FirstBootInitializer`（首次自举）与 `SchedulerModule` 启动自愈会自动跑全市场
（5579 只 × 全阶段）。它们与快速模式共用**单飞**的 `DataBackfillService`，实测导致
`POST /api/boot/start` 恒返回 409「回填已在运行中」——首启永远开始不了。现在的规则：

- **首启让路**：`boot.json` 非 `ready` 时，首次自举 / 启动自愈 / warmup 全市场 K 线补齐全部跳过
  （`FirstRunGate`，`AgentApp` 在容器启动前按 boot.json 设置）；基准指数（5 只）照常采，就绪判定要用。
- **首启抢占**：`BootstrapService.start` 在未 ready 时若仍有自动回填在跑 →
  `cancel()` + 等 idle（≤60s）再跑快速模式；已 ready 后的手动全量回填仍按原语义 409，不打断用户任务。
- **接力**：快速模式就绪后由 `BackgroundBackfillService` 接管全量（延迟 + 让路 + 续跑）。
- **观察即落盘**：数据本来就齐的老库（数据齐但从未点过快采）在首次 `status()` 时写入
  `boot.json` `stage=ready`，避免每次启动重跑 seed、并让后台补数能启动。
- **基准指数**：快速模式先采 3 次（退避 2s/4s），仍失败则 `stage=failed`，错误信息明确提示
  「基准指数采集失败（数据源限流），请稍后重试」；缺 LLM Key 时优先提示补 Key。

## 6. 后台全量补数

- **启动时机**：进入主界面后延迟 1–2 分钟启动，先把首屏让给用户
- **范围**：全部 universe × 全阶段；深度默认 5 年（回测需要更长历史，可配置）
- **让路**：用户触发单股补数（`ensure_data`）时，后台当前批次完成后暂停，单股完成后续跑；
  避免与用户抢上游配额
- **续跑**：进度以服务端为准（同 sinceDate 断点续跑），刷新/重启可见
- **可观测**：逐股进度走已有 `DataCollectProgress` SSE；阶段进度走 `/api/data/backfill/progress`

## 7. 准备页 UX

- 三步条：LLM → 自选 → 采集
- 采集步骤：逐股列表（名称 / 状态 / 耗时 / 失败原因 / 重试 / 跳过）+ 总进度 + ETA
- 固定说明文案：「全市场数据会在进入主界面后于后台补齐，不影响单股诊断」
- LLM 未配置：页面直接输入 API Key（可选网关地址），保存即热生效并写 `config.json`（600）；
  TUI `/setup` 提供掩码输入，走同一接口
- CLI 等价入口：TUI `/setup`——幂等（已就绪不动；缺数据触发快速补采）并轮询显示进度
- 页面按钮「检查并补数据」与 TUI `/setup` 同语义：就绪不动、采集中只观察、缺数据才启动
- 左上角「← 返回 来源页」：返回目标跟随来源页（`?from=`，状态条与启动门禁自动带上；
  非法/缺失回退 `/`；名称与图标取 route `meta.title` / `meta.icon`——首页 🏠 / 对话 💬 /
  回测 📈 / 批量 📋 / 板块 🧭 / 设置 ⚙️ / Agent 🤖（图标悬停显示页面名称）；
  键盘可达：原生锚点 Tab 聚焦、Enter 返回，`focus-visible` 有描边，
  `aria-label=返回<来源页>页面`（图标 `aria-hidden`，读屏只念一次）；
  `role="link"` + `tabindex="0"` 兜底（锚点行为被覆盖时仍可聚焦/触发）；
  点击/Enter 有 160ms 按下反馈（WebUI 以鼠标为主，键盘交互以 TUI 为准）；
  未就绪时同样可用，属显式逃生口）

## 8. 主界面配套

- **全局状态条**：后台补数期间常驻，可展开看阶段/逐股；完成后收起，设置页保留入口；
  右侧始终提供进入 `/setup` 的链接（只跳转，不直接触发补数）
- **空状态三态**：未就绪（采集中）/ 确实没有 / 出错（源不可达），禁止笼统「暂无数据」
- **设置页**：数据 freshness、下次调度时间、7 个任务状态（`/api/scheduler/status`）、手动触发

## 9. API 与状态

| 端点 | 作用 |
|---|---|
| `GET /api/boot/status` | 聚合：stage / ready / llm / watchlist 逐股 / phases / background（phases 为精简进度：status/completed/total/errorCount，不含 doneCodes 与 errors 明细） |
| `POST /api/boot/start` | 启动快速初始化（默认 10 只 / 1 年；可传 codes、sinceYears） |
| `POST /api/boot/skip-stock/{code}` | 跳过失败自选（标记降级，不阻塞进入） |

复用：`/api/data/backfill/progress`、`/api/data/readiness`、`/api/data/stats`、`/api/scheduler/status`。

**持久化**：`~/.free-harness/runtime/boot.json`（stage、mode、sinceDate、startedAt、done、跳过列表）。
首启判定 = `boot.json` 不存在；已完成用户直接进主界面。

## 10. 实施拆分

**后端**
- `DefaultWatchlist` 常量 + `AccountStore` 幂等 seed（`bootstrap.defaultWatchlist` 覆盖）
- `BootstrapService`：状态机（检测 → 快速 backfill → ready）、失败/跳过、后台任务编排（延迟/让路）
- `/api/boot/*` 路由

**前端**
- `/setup` 路由 + 路由守卫 + `boot` store（轮询 status，SSE 更新逐股）
- 准备页（三步条 + 逐股进度）、全局状态条、空状态三态

**测试**
- `BootstrapService` 状态机（幂等、skip、重启续跑）
- 预置自选 seed 幂等/配置覆盖
- 准备页组件测试（步骤流转、失败跳过、ready 跳转）

## 11. 不做 / 待定

- 准备页填写 LLM key 并写 config（第一版只检测 + 指引；后续可做 loopback-only 写入接口）
- 紧急「受限模式」进入主界面（待定；数据源全挂时的兜底）
- 多账户首启选股（首启只写 `default`）
- 后台补数的优先级队列（第一版用「暂停让路」，不做完整调度器）
