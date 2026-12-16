# 运维接口（无界面入口，给 curl / 脚本用）

这个系统里有一批接口**故意没有前端入口**：它们是运维动作，用命令行比点按钮更自然，
或者需要人工判断时机。2026-11-21 的死代码审计把它们单独列了出来——它们不是"写完忘了接线"，
而是"只给运维用、但一直没写进文档"。这份文档补上。

> 判断标准：**前端/TUI/agent 工具都不调它，但运维确实需要它。**
> 与之相对的另一类——"功能完备但没接线"，比如 `/api/analysis/{code}/report`（诊断报告 HTML）
> ——是有界面价值的，正在接进 WebUI，不在这里。

## 鉴权

默认只绑 loopback（`127.0.0.1`），本机直接调不用 token。

一旦把 `freeway.http.server.host` 设成非 loopback，`/api/admin/**`、MCP 管理面以及
整组 `/api/chat/**`（对话/审批/会话写入）就暴露到局域网。此时若配置了
`HARNESS_ADMIN_TOKEN`（env / `-D` / `config.json`），**非 loopback** 客户端必须带：

```bash
curl -H "Authorization: Bearer $HARNESS_ADMIN_TOKEN" ...
```

loopback 客户端始终免 token（否则本机 WebUI 的管理按钮全废）。直接远程 Web 不会自动带
Bearer，建议用带鉴权的 loopback 反代；TUI 会读取 `HARNESS_ADMIN_TOKEN` 并自动加 header。

## 数据采集

| 接口 | 用途 | 注意 |
|---|---|---|
| `POST /api/data/collect?scope=all&force=1` | 全市场补齐到最近交易日 | **单飞**：已在跑会返回 `in_progress` 并忽略本次。`force=1` 无视 3 天陈旧窗口，只跳过已到最近交易日的票 |
| `POST /api/data/collect?code=600519` | 单只增量采集 | 批量在跑时快速失败返回"采集已在运行中" |
| `POST /api/data/backfill?phases=kline_daily&codes=600519,000001&since=2020-01-01` | 深补指定阶段/代码 | 异步，进度查 `GET /api/data/backfill/progress`；`DELETE /api/data/backfill` 中断（几秒内生效，冷却等待也可打断） |
| `GET /api/data/backfill/progress` | 深补进度 | |
| `GET /api/data/coverage` | 覆盖账本：最早/最新交易日、缺口分段 | 判断"还差多少"用这个 |
| `POST /api/data/coverage/rebuild` | 重建覆盖账本 | 库被外部改过、或迁移后账本对不上时用 |
| `GET /api/data/freshness` | 各数据集新鲜度 | |
| `GET /api/data/sources` | 源健康台账（每 source×op 一行） | 看 `successRate`/`cooldownMs`/`available`/`recoveryWindowMs`；排查"为什么某个源不工作"先看这里 |

## 分钟线（事后校验/诊断佐证）

| 接口 | 用途 | 注意 |
|---|---|---|
| `GET /api/minute/{code}?period=5m&date=2026-11-25` | 读本地某日分钟线 | 不触网；`date` 省略取最新已存日；无数据返回 `bars: []` + note |
| `GET /api/minute/{code}/coverage?period=5m` | 已落盘交易日与覆盖统计 | 先看这里判断要不要拉取 |
| `POST /api/minute/{code}/fetch?period=5m&count=640` | 拉取最近窗口并落盘 | 唯一触网入口；源端不可用返回 502（≠ 无数据）。`period` 支持 1m/5m/15m/30m/60m，`count` 上限 640 |

分钟线不参与回测/评分；存储与边界见 `docs/data-layer-v3.md` §5.9。

## 周期线（周/月）

| 接口 | 用途 |
|---|---|
| `POST /api/data/periods/rebuild?market=CN&period=WEEKLY` | 从日线重建周线（`period` 省略则三周期全建） |
| `GET /api/data/periods/rebuild` | 重建进度 |

周/月线 100% 由日线派生，日线补齐后如果周月线日期落后，跑一次这个即可。

## 事件与因子

| 接口 | 用途 |
|---|---|
| `POST /api/data/events/sync?code=600519` | 从数据源同步公司事件（需 hithink key） |
| `GET /api/data/events/audit?code=600519` | 审计事件表与因子是否一致 |
| `POST /api/data/events/import` | 手工导入事件 |
| `GET/POST /api/data/factors/{code}` | 查/改某只股票的复权因子 |

## 因子面板与多策略回测

| 接口 | 用途 | 注意 |
|---|---|---|
| `POST /api/admin/factor-panel/build?from=2025-01-01&to=2025-06-30&lag=90` | 异步预构建面板 | 面板被显式关闭（`-Dfactor.panel.enabled=false`）时拒绝；单飞，回测期间不可同时构建；当日不建面板 |
| `GET /api/admin/factor-panel/build/progress` | 当前/最近一次构建进度 | `done/total`、`currentDate`、`elapsedMs` |
| `GET /api/admin/factor-panel/status?lag=90` | 面板版本/修订/覆盖/占用 | 当前版本与修订目录；`maxBytes` 为清理上限；`stats` 为进程内命中/构建统计 |
| `POST /api/admin/factor-panel/invalidate` | 手工失效面板 | 递增数据修订号，下一次读取立即切换新目录；回测/构建运行中返回 409 |
| `POST /api/backtest/multi?strategies=...&start=&end=&capital=[&profileId=&profileFingerprint=&params=]` 或 `strategySpecIds=a,b` | 异步多策略回测 | 普通模式同步校验画像并固定单 pin；E7 `strategySpecIds`（逗号 1–8，互斥 strategies/单数 strategySpecId）逐 spec 解析（未知/受控覆盖 400 不建 job/不登记 usage）并固定每 plan 的 specId/baseStrategy/params/pinned 快照；逐策略/逐 plan 执行，结果落盘后各登记一条 historical usage `backtest:<jobId>:<strategy|specId>`（无 active/sync 重复） |
| `GET /api/backtest/multi/{id}` | 多策略 job 状态 | 返回 `phase/panelDone/panelMs`、逐策略 `elapsedMs/metrics/resultFile` 及 `strategySpecIds`（普通模式 null）、顶层 `profileId/profileFingerprint/profilePin`（spec 模式仅所有 plan 共享同一 pin 时填，否则 null）、结果项 `strategySpecId/baseStrategy/profilePin`（普通模式 null）；结果文件含 `profilePin` |

多策略 job 与单策略 job 共用 `BacktestGuard`：同一时间只跑一轮；面板关闭时自动退化为顺序运行。

`BacktestGuard` 同时是**回测与数据采集/事件同步/维度预热的互斥锁**（同一份 SQLite，
跨线程事务会让回测查询被拒）：
- 采集进行中提交回测：异步 job 等待采集结束（最多 30 分钟），同步端点最多等 5 分钟、
  超时返回 409「数据采集进行中」；不再在回测中途抛 `DbRejectedException`。
- 回测/面板构建进行中触发采集：定时采集让路等待回测结束（最多 30 分钟），
  事件同步与维度预热在采集租约释放后依次占位。

## 数据包（跨机搬运）

| 接口 | 用途 |
|---|---|
| `POST /api/admin/export-datapack` | 导出数据包（换机器、备份） |
| `POST /api/admin/import-datapack` | 导入数据包 |

这两个能替换整个市场库，所以纳入 `AdminAuth` 保护。

## 代价很高、故意不接界面的接口

| 接口 | 为什么不接按钮 |
|---|---|
| `GET /api/analysis/{code}/report` | **默认已经便宜了**：只渲染最近一条正式诊断（毫秒级、不调 LLM）；但 `?refresh=1` 会现场重跑整轮 DAG（1–2 分钟 + 一次 LLM），脚本里要不要加这个参数自己掂量 |

这条记录是 2026-11-21 接线时实测出来的——审计只能看出"没人调用"，看不出"调了要多久"。

## 典型操作

**新机器第一次把数据补齐**

```bash
BASE=http://127.0.0.1:PORT
curl -s "$BASE/api/data/coverage"                       # 看最早/最新与缺口
curl -s -X POST "$BASE/api/data/collect?scope=all&force=1"
curl -s "$BASE/api/data/collect/progress" 2>/dev/null || true
curl -s "$BASE/api/data/coverage"                       # 复查
curl -s -X POST "$BASE/api/data/periods/rebuild"        # 周月线跟日线对齐
```

**某个源突然不工作**

```bash
curl -s "$BASE/api/data/sources"
```

看 `available=false` 的那行：`recoveryWindowMs` 是当前冷却窗口（东财 6h 起、翻倍到 24h），
`lastErrors` 是最新三条失败原因。不要为了"快点恢复"反复重探——实测重探会延长封禁。

**深补某段历史**

```bash
curl -s -X POST "$BASE/api/data/backfill?phases=kline_daily&codes=600519&since=2019-01-01"
curl -s "$BASE/api/data/backfill/progress"
```

`since` 早于历史地板会被 400 拒绝并给出地板日期，不会静默改道。

## 已知的"需要人判断"的节奏

- **腾讯 K 线**：全局 2 req/s 是常态上限；补数量大时用 `-Dcollect.tencent.minIntervalMs=1000`
  起进程，跑完再回默认。三个入口同时 501 时系统会进入冷却等待，不要手动重试。
- **东财 push2his 日线**：实测会被单独封（同 host 的 trends2/fflow 正常），封禁窗口内
  一个请求都不发。
- **全市场 force 补齐**：19 分钟量级（5533 只），中途可能因限流提前中止本轮留待下一轮，
  这是设计行为，不是失败。

## 运行时/构建

| 接口 | 用途 |
|---|---|
| `GET /api/runtime/description` | 运行状态/profiles/配置键名/容器组合（不含配置值） |
| `GET /api/runtime/build-info` | 构建标记：version/commit/branch/builtAt/dirty/javaVersion |
| `GET /api/routes` | 已注册路由身份 |
| `GET /api/roles` | 诊断角色目录 |

`build-info` 由 `build.sh` 在构建时写入；本地直接 `jeno build` 没有该资源时回退 `dev`。

## StrategySpec 策略规格（E6）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/strategies` | 全部 id 所有版本 `{ok,count,strategies}`（AdminAuth.requireStrict） |
| POST | `/api/strategies` | 创建 v1 DRAFT 201 `{ok,strategy}`；重复 id 409；非法 400 |
| GET | `/api/strategies/{id}?version=N` | 缺省最新版本 / 指定版本；不存在 404 |
| PUT | `/api/strategies/{id}` | 最新为 DRAFT 原地改，否则新建下一 DRAFT 版本；200；不存在 404；body id 不一致/非法 400 |
| DELETE | `/api/strategies/{id}` | 仅删最新 DRAFT（非 DRAFT 400）；`{ok,deleted:true}` / 404 |
| POST | `/api/strategies/{id}/versions` | 基于最新版本叠加 body 字段新建下一 DRAFT（body 可空）201 |
| POST | `/api/strategies/{id}/publish[?version=N]` | 缺省最新 DRAFT → PUBLISHED；同 id 其它 PUBLISHED 自动 DEPRECATED；同步 active usage |
| POST | `/api/strategies/{id}/retire[?version=N]` | PUBLISHED/DEPRECATED → RETIRED；退役当前 PUBLISHED 清 active |
| GET | `/api/strategies/gc/preview` | GC 预演 `{generatedAt,candidates,counts}`（DRAFT 过期 delete / RETIRED 过期 purge；保留期 `strategy.gc.draftDays=30`/`retiredDays=365`） |
| POST | `/api/strategies/gc` | body `{dryRun:boolean[,actor]}`（必须显式 boolean，否则 400）→ `{dryRun,candidates,applied,warnings,errors}` |

单策略回测 `POST /api/backtest/run` / `POST /api/backtest/jobs` / `submit_backtest` 支持可选
`strategySpecId`：支持 `id`（默认最新 PUBLISHED）或 `id@N`（必须 PUBLISHED）；提交时解析
`resolveBacktestParams`（无 published/未知/版本非 PUBLISHED 或覆盖受控键 strategy/profileId/
profileFingerprint/params → 400，不创建 job/usage），解析结果固定进入 job（baseStrategy、画像
pin、params、strategyParams + 运行 overrides），job/多策略结果 `strategySpecId` 保留请求 ref。
`/api/backtest/multi` 使用 `strategySpecIds`（1–8 个 specRef，同样要求 PUBLISHED；单数
strategySpecId 仍 400）。
