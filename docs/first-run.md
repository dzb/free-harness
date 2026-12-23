# 首次启动：准备页与快速初始化

> 状态：**已实施（2026-11-19）**——后端 `BootstrapService` / `runtime/boot.json` /
> `/api/boot/*` 三端点 / 预置自选 seed / `BackgroundBackfillService`（延迟 + 让路 + 续跑）；
> 前端 `/setup` 准备页 + 全局状态条 `BootStatusBar`。API 前缀 `/api/boot/`。
> 关联：`AGENTS.md`（数据/调度不变量）、`docs/configuration.md`、`STORAGE.md`

## 1. 目标

新装后从「启动」到「可用」的等待过程**可见、可等待、可恢复**：
- 首启进入专门准备页，数据就绪前不进主界面
- 首启只采自选股 × 默认窗口（`collect.historyYears`，默认 **3 年**、年初对齐；分钟级），
  全市场数据进主界面后后台补
- 所有长任务都有进度显示与查询能力，刷新/重启可续

## 2. 流程

```
准备页：服务就绪 → LLM 检测 → 确认自选（预置 10 只） → 快速采集（默认 3 年） → 进主界面
跳过准备页（返回主界面 / TUI Ctrl-C）→ 延迟 N 秒后未就绪则自动快速采集
主界面：全局状态条显示后台全量补数进度，不阻塞使用
```

## 3. 就绪硬门禁（满足才进主界面）

- 股票索引（`StockInfoIndex`）与 universe 已就绪
- LLM 已配置（`GET /api/analysis/health` → `llm=configured`）
- 自选股 ≥ 1
- 每只自选：日线覆盖到 sinceDate（默认窗口 = `collect.historyYears` 年、年初对齐）；
  老股票 ≥250 根（约 1 年），上市不足 1 年的次新股按自身历史至少 120 根；
  基本面覆盖 sinceDate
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
| `kline_daily` | 默认窗口（3 年，年初对齐） | 主采集；老股票 ≥250 根，次新股 ≥120 根 |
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
- **基准指数**：快速模式最多采 3 次，重试等待按腾讯限流**剩余冷却**（`TencentRateLimiter`
  `remainingCooldownMs()`，封顶 150s；未限流则 2s 起步短退避）。**0 根不算成功**——源端放行
  但返回空同样计失败（旧日志「5 ok」与「0 根」自相矛盾）。仍失败则 `stage=failed`，错误信息
  带剩余冷却秒数（「基准指数采集失败（数据源限流，剩余冷却 Ns）」）；缺 LLM Key 时优先提示补 Key。
- **跳过准备页 = 仍然准备**：`POST /api/boot/defer`（WebUI「返回主界面」/ TUI 离开准备页）后，
  `bootstrap.background.delaySeconds`（默认 90s）内若仍未就绪，自动执行快速采集（自选为空用预置
  10 只），完成后接力后台全量；延迟内用户手动「开始准备」则该次 defer 作废。
- **零门禁（2026-11-19 设计变更）**：`ready` / `LLM_API_KEY` **都不再是进入 UI 的门槛**。
  TUI 与 WebUI 只要后端可达就进主界面；`boot.json` / `/api/boot/status` 的 `ready` 降级为
  **观察值**，只用于状态展示与后台调度，不参与任何 UI 阻断。未配置 LLM 时顶部状态条显示
  「LLM 未配置 · 去设置」，对话/诊断按统一口径提示「LLM 未配置：请在 /setup 配置 API Key」，
  其余功能照常。`/setup` 是**设置页**（任意时刻可进，保存即热生效），不是首启门。
- **后台全量补数默认关闭**：`bootstrap.background.enabled` 默认 `false`——不在用户没要求时
  占满单飞回填服务与上游配额。需要时用 agent 的 `backfill_data {all:true}`、或显式设
  `bootstrap.background.enabled=true`。
- **启动自愈只补新鲜度，不参与深度窗口**：`SchedulerModule` 的启动自愈只对
  `stock_info`/`news`/`fundflow` 三个阶段走 `resume()`（跳过已完成、只补落后的），
  不套 `collect.historyYears`——否则升级后会把全市场重拉一遍。深度由首启快速模式、
  后台全量补数和显式深补负责。

## 6. 后台全量补数

- **启动时机**：进入主界面后延迟 1–2 分钟启动，先把首屏让给用户
- **范围**：全部 universe × 全阶段；深度跟随统一窗口 `collect.historyYears`（默认 3 年、
  年初对齐；`bootstrap.background.depthYears` 可单独覆盖）
- **让路**：用户触发单股补数（`ensure_data`）时，后台当前批次完成后暂停，单股完成后续跑；
  避免与用户抢上游配额
- **续跑**：进度以服务端为准（同 sinceDate 断点续跑），刷新/重启可见
- **可观测**：逐股进度走已有 `DataCollectProgress` SSE；阶段进度走 `/api/data/backfill/progress`

### 6.1 倒序深补与水位线

显式深补（`POST /api/data/backfill?since=`，后续 `backfill_data` 工具同口径）走独立的
**窗口外层 / 代码内层**引擎（`DataBackfillService.runDeep`）。语义是**数据必须连续**：

- **窗口切分**（`BackfillWindow`）：单窗容量 = 数据源单段上限 `TencentKLineClient.PAGE_SIZE`
  （640 根），按交易日历折算自然日边界，从今天往回切到 `since`，相邻窗口无缝无叠。
  例（since=2020-01-01）：`[2024-03-29,今天] → [2021-08-17,2024-03-28] → [2020-01-01,2021-08-16]`
- **窗口外层、代码内层**：先把最近窗口在全市场跑一遍，再进更老窗口。一只代码只有当前窗口
  完成（成功，或确认「源端无此段」）才允许进入更老窗口——绝不跳过中间段去补更老的段
- **水位线**（`BackfillWatermark`）：per (topic, code) 记「已连续覆盖到的最早日期」，落
  `runtime/backfill/deep-<since>.json`（与 progress.json 同目录）。重启后跳过已完成窗口、
  从中断处继续，**不重跑已完成代码**。同 `sinceDate` = 续跑（水位线 + doneCodes 都保留）；
  换 `sinceDate` = 新任务（新文件）
- **只拉 `kline_daily` + `fundamentals`**：`kline_weekly` / `kline_monthly` 由
  `POST /api/data/periods/rebuild` 从日线派生，不逐只拉；其余阶段（stock_info/news/fundflow/
  announcements）照旧按自己的新鲜度规则跑
- **源端无此段**（停牌/退市）：不算成功也不算失败——水位线照常推进（否则永远卡住），
  但记进水位线文件的 `exceptions`，供覆盖报告如实列出
- **QFQ 存量代码不走分窗**：`ingestRaw` 在 hasQfq 时会先删三周期再写，逐窗写会把历史截断；
  这类代码一次性全史回填并完成 qfq→raw 切换后再推进水位线
- **水位线"一个交易日"容差**（2026-11-21 修）：`since` 落在非交易日（元旦/周末/长假起点）时，
  能到手的最早数据是该日之后的**首个交易日**；旧判定只认 `coveredTo <= since`，把 2019-01-02
  当成"没覆盖到 2019-01-01"，每次重启把已补 2897 只整批重做。现在 `coversTo` / `seedValue`
  都按"target 非交易日且 covered 是其首个交易日"判覆盖（target 本身是交易日则仍算真缺口），
  历史水位线文件不改写即可被正确识别；`TradingCalendar` 补入 2019–2021 休市日（按库内
  交易日实测反推，730 个交易日）
- **网络错误 ≠ 源端无此段**（2026-11-21）：腾讯分页任何一页失败、东财 `rc≠0`/缺 `data`/非 JSON
  都抛错（不返回半截/空），只有"请求成功且 0 根"才算源端无此段；异常不写 exception、
  不推进水位线（旧行为会把 `header parser received no bytes` 记成无数据永久跳过）
- **按库播种**（2026-11-19 修，用户机实测）：进窗口循环前先用库中已有覆盖填水位线——
  `earliest ≤ since` → 播到 `since`（整段都在库里，一个请求都不发）；`earliest > since` →
  只播到 `earliest`；库中无数据 → 不播。播种只为尚未覆盖的代码做（幂等，不破坏续跑），
  每码一次 `earliestDate` 查询（5533 只约 190ms，不做全表扫描）。日志三段口径：

  ```
  [deep] 播种：已覆盖 N 只 / 待探针 P 只（上市前未知）/ 待补 M 只
  ```

- **上市前探针**：`待探针` 的代码（库里有数据但起点晚于 since）只在缺口
  `[since, earliest-1]` 上打 1–2 次请求：0 根 → 判为「上市前无数据」，水位线播到 `since`
  并记 exception（`[deep] {code} 上市前无数据 [since,earliest) — 播种为已覆盖`）；
  有数据 → 按正常窗口写入（说明是真缺口）。探针同样受让路闸门、限流冷却与暂停标志控制，
  失败不推进水位线（下次续跑重试）。
  后续可通过 `stock_info` 补上市日期，把这批探针降到 0。
- **限流不是失败**（2026-11-20 修）：撞腾讯限流（`TencentRateLimiter`）时**限流期间不发任何请求**，
  等待取**实际剩余冷却**（`remainingCooldownMs()` 原值 + 0–20% 抖动）后重试同一代码/同一窗口——
  不跳过、不推进水位线，也不计入连续失败；连续 3 次限流后本任务内降速 200ms → 1000ms/请求
  （日志 `[deep] 降速至 1000ms/请求（限流）`）。"被限流时的空页"同样按限流重试：
  空结果 + `isBlocked()` 不得判成「源端无此段」，否则水位线会错误推进
- **指数退避**（2026-11-20 再修，实测教训）：旧版把单次等待封顶 180s，而服务端封控是 5 分钟级——
  每 180s 在封控期敲门一次，腾讯把冷却从 30s 抬到 308s。现在同一任务内连续限流时等待按
  1×→2×→4×… 倍增（封顶 30 分钟，日志 `[deep] 限流退避 Lv.N：等待 Ns`）；
  **退避 3 次仍被限流 → 任务转 `paused`**（`pausedUntil` = now + 下一档退避），
  由后台定时器到点自动续跑，不再永久占用工作线程
- **冷却等待可被取消打断**：等待按 1s 分段，每段检查 `cancelled`（顺带跟上被别处加长的封控），
  `DELETE /api/data/backfill` 在 ≤1 段内生效——phase 置 `cancelled`、`running=false`，
  不再"装死等完冷却"（实测旧版取消后仍在 11:32/11:35 各等了一轮）
- **降速 / 分片 / 错峰（`collect.backfill.*`）**：深补每请求间隔默认 2000ms（钳 500–10000，窗口与探针共用）；
  代码按 `chunkSize`（默认 1000）分片，片间休息 `chunkRestMs`（默认 5 分钟，分段可取消），
  日志 `[deep] 分片 1/6：000001..001000 → 片间休息 300s`；`nightOnly=true` 时只在 22:00–07:00 推进，
  白天置 `pausedUntil` 到下一个 22:00
- **东财深度备源（`EastmoneyKLineClient`）**：腾讯冷却/禁用时深补自动切东财 push2his
  （日志 `[deep] 源切换 tencent → eastmoney（腾讯冷却中）`，进度里 `source` 如实暴露）。
  口径：**fqt=0 不复权**（实测 fqt=1 是前复权，与库内 `NONE` 差一个分红缩放，锚点校验必拒）；
  成交量单位=手、成交额=元（600519 2024-11-18 实测与库内一致）。切源后先过 `AnchorValidator`
  重叠区校验，不过 → 跳过该码并记 `source_rejected`（不推进水位线）。北交所暂不支持东财（`source_rejected`）。
  能力声明：tencent/eastmoney = 全史；sina ≈500 根、hithink ≈420 天（只当浅源，绝不用于深补兜底）
- **粘性降级**（2026-11-20 修，实测 12:47 全量）：路由器只看"当前是否 blocked"，冷却一结束
  `tencentUsable()` 又变 true，于是回头再撞一次 → 封控从 30s 升 120s，东财永远用不上。
  现在本任务内记录腾讯限流：连续 2 次（或封控等级 ≥2）→ `preferEastmoneyUntil = now + 30min`
  （`collect.backfill.tencentRetryAfterMs` 可配），期间即使冷却结束也不回腾讯；
  到期允许**一次**腾讯试探——成功 `腾讯试探成功，恢复为主源` 并清除标志，失败按 2× 顺延
  （封顶 2h）。日志 `[deep] 腾讯连续限流，本任务 30 分钟内改用东财`；进度 `sourceSticky=true`
- **探针也走选源**（2026-11-20 修）：探针循环里原有一条"腾讯封控即等待"的前置闸门，
  腾讯一被封就永远走不到东财（实测全量 12:39 探针连续退避、同任务窗口路径却能切源）。
  现在探针与窗口共用 `fetchDeepBars` 选源；"空页=限流"只对**实际走腾讯**成立，
  东财的空页是真实的「源端无此段」
- **暂停后自动续跑**（2026-11-21 重做）：单个监督线程循环等待 `pausedUntil`，**幂等且可重入**
  （resume 期间再次暂停不会被丢）；续跑异常打 ERROR 并 60s 重试；进程重启后若磁盘进度
  `paused` 且 `pausedUntil` 已过，启动时自动续跑一次（`pausedUntil` 随 progress.json 落盘）。
  `get_job_status(kind=backfill)` 暴露 `pausedReason` / `pausedUntil`
- **源健康恢复窗口**（2026-11-21）：`SourceHealth.available()` = 连续失败 ≥3 **且** 距最后一次失败
  < 5 分钟才不可用——超窗自动可重探（旧实现一旦置 false 永久不可用，深补只剩腾讯 → 停在 52%）；
  每源保留最近 3 条错误文本，`/api/data/sources` 暴露 `lastErrors`
- **双源不可用 ≠ 限流**（2026-11-21）：`NoSourceAvailableException` 立即暂停并说明原因，
  不再进"限流退避 Lv.N 等待 5s（剩余冷却 0s）"的空转循环
- **进度可见性（2026-11-20）**：`BackfillProgress` 增加 `stage`（`seeding|probing|windows|done`）、
  `probesDone/probesTotal`（探针实时进度，每处理完一只 +1）、`windowIndex/windowTotal`；
  `completed` 语义不变（完全覆盖到 since 的只数），只在窗口收尾更新——搭配 `stage` 读就不会误判卡死。
  探针进度**节流落盘**（每 20 只或每 10 秒一次）：崩溃最多丢 20 只的展示进度，水位线仍逐只持久化
- **优先级**：显式深补独占回填服务（单飞），后台全量让路，深补完成后自动继续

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
| `GET /api/boot/status` | 聚合：stage / ready / llm / watchlist 逐股 / phases / background（phases 为精简进度：status/completed/total/errorCount，不含 doneCodes 与 errors 明细）；**`layout: {homeDir, appDir, appDirSource, dataDir, dataSource, configDir, logsDir, runtimeDir}`**——appDirSource ∈ `install|dev`、dataSource ∈ `override|app-dir`，与启动 banner 同口径 |
| `POST /api/boot/start` | 启动快速初始化（默认 10 只 / `collect.historyYears` 年；可传 codes、sinceYears） |
| `POST /api/boot/defer` | 跳过准备页：`bootstrap.background.delaySeconds`（默认 90s）后仍未就绪则自动快速采集；期间手动 start 使本次作废 |
| `POST /api/boot/skip-stock/{code}` | 跳过失败自选（标记降级，不阻塞进入） |

复用：`/api/data/backfill/progress`、`/api/data/readiness`、`/api/data/stats`、`/api/scheduler/status`。

**持久化**：`~/.free-harness/runtime/boot.json`（stage、mode、sinceDate、startedAt、done、跳过列表、
dataDir（兼容读旧字段 appDataDir）——与本次解析不一致视为首启）。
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
