# StrategySpec 策略规格（E6–E8）

> 状态：已实现（E6/E8，2026-12-16）。模型/校验/版本化存储/生命周期/GC/HTTP/usage/回测解析见下；
> 不执行任意策略逻辑，`baseStrategy` 委托 `StrategyPlugin` 插件。

## 模型

`com.jujin.harness.strategy.spec.StrategySpec`（record）：

| 字段 | 说明 |
|---|---|
| `id` | `[a-z][a-z0-9_-]{1,63}`（策略规格 id） |
| `name` | 1–80 字符 |
| `description` | 可选，≤500 |
| `baseStrategy` | 必须是已注册插件 id（`plugins.all()` 精确 id，如 momentum/value/garp/aigu/aigu2） |
| `profileId` | 可选；非空时必须是存在的自定义评分画像 |
| `profileFingerprint` | 可选；客户端传入必须等于画像当前指纹，缺省由 registry 计算写入 |
| `params` | 自定义因子参数（扁平或按 custom ref；profileId 非空时经 `CustomProfilePin` 校验 refs/DSL） |
| `strategyParams` | 策略运行参数白名单（start/end/capital/warmupDays/maxDrawdown + 回测旋钮），值为有限数/布尔/字符串 |
| `tags` | ≤10 个，每个 1–32 字符 |
| `createdAt` / `updatedAt` | epoch ms；update 保留 createdAt、刷新 updatedAt |

构造深拷贝为不可变 Map/List（`StrategySpec.freezeMap`），`toJson()` 每次返回新的可变深拷贝；
`fromMap` 容错还原；`validateShape` 做不依赖 registry 的形状校验（id/name/description/tags/
baseStrategy/strategyParams 白名单与标量类型）。无 `profileId` 时 `params` 必须空且
`profileFingerprint` 必须为 null。

## 存储（E8 版本化）

- `strategies/{id}/v{version}.json`（`DataLayout.strategiesDir()`：`~/.free-harness/strategies`），0600 原子写
  （`AtomicWrite.writePrivate` 写 pretty JSON）；旧 `strategies/{id}.json` 兼容只读视为 v1/PUBLISHED；
  并发版本分配/发布由 `.locks/{id}.lock` + 原子占位协调。
- tombstone 落 `strategies/tombstones.jsonl`；生命周期审计落同级 `audit/strategies.jsonl`；
  损坏/版本不一致文件读取返回 null、列表忽略。

## StrategyRegistry

构造 `(Path root, StrategyPluginRegistry plugins, CustomScoringProfileStore profiles,
FactorDslRegistry dslRegistry)`；默认构造 `DataLayout.strategiesDir()`（无插件/画像，仅占位）。

- `Result(boolean ok, StrategySpec spec, String code, String message)`；错误码：
  `INVALID_ARGUMENT` / `CONFLICT` / `NOT_FOUND` / `STORE_ERROR`。
- `create(spec)`：校验形状/插件/画像/params/fingerprint；重复 id → `CONFLICT`；成功
  落盘并登记 usage；usage 失败 fail-closed（删除新文件，返回 `STORE_ERROR`）。
- `update(id, spec)`：id 路径不符/校验失败 `INVALID_ARGUMENT`；不存在 `NOT_FOUND`；保留
  createdAt 刷新 updatedAt；usage 失败恢复旧文件并返回 `STORE_ERROR`。
- `get(id)` / `list()`（按 id 排序）/ `delete(id)`（不存在 `NOT_FOUND`；删除后清除 active，
  清除失败恢复旧文件并返回 `STORE_ERROR`）。
- usage：create/update 成功后 `recordUsage("strategy", "strategy:"+id, profile customRefs, true)`
  （update 移除画像或换画像时传空/新 refs 清理旧 active，不残留）；delete 清除 active。
- `resolveBacktestParams(id, overrides)`：未知 id → IAE；override 出现受控键
  `strategy`/`profileId`/`profileFingerprint`/`params` → IAE；输出：
  `strategy=baseStrategy`，有画像时 `profileId/profileFingerprint/params`（spec params 的深拷贝），
  `spec.strategyParams` 先摊平再叠加 overrides（`strategySpecId` 不写入结果）；其它运行参数/
  `start/end/capital/warmupDays` 可覆盖。

## HTTP（`StrategyHandlers`，`AdminAuth.requireStrict`）

- `POST /api/strategies` → 201 `{ok,strategy}`；重复 409；非法（含 malformed JSON body）400。
- `GET /api/strategies` → 200 `{ok,count,strategies:[...]}`。
- `GET /api/strategies/{id}` → 200 `{ok,strategy}` / 404。
- `PUT /api/strategies/{id}` → 200/404/400（body id 与路径不一致 400）；malformed body 400。
- `DELETE /api/strategies/{id}` → 200 `{ok,deleted:true}` / 404。
- 错误响应 `{ok:false,code,error}`；`STORE_ERROR` 500。路由在 `BacktestModule` 注册。

## 回测接入

- `BacktestModule` 绑定 `StrategyRegistry`（`DataLayout.strategiesDir()` + 插件注册表 +
  画像存储 + DSL 注册表）。
- `BacktestRunService` 注入可选 `StrategyRegistry`（保留 9/13 参兼容构造，14 参 @Inject）。
  `execute`/`submit` 入口先解析 `strategySpecId`：有则 `resolveBacktestParams(id, p)`（未知/
  覆盖冲突 IAE → HTTP 400，不创建 job/usage）；`submit` 将解析后的参数 map 固定传入 job
  （job 线程不二次解析），随后按解析结果走 `resolveProfile`/pin/usage（profileId/
  profileFingerprint/params 与 spec 一致）。无 `strategySpecId` 行为不变。
- `BacktestHandlers.params` 透传 `strategySpecId`（query）；`BacktestJobSubmit` body 全量键复制；
  `BacktestAbility.submit_backtest` 新增可选 `strategySpecId`（string），工具面仍 89。
- 多策略 `/api/backtest/multi` 暂不支持 `strategySpecId`（传非空返回 400；仍用 profileId/
  strategies/params）。

## 边界

- 只声明配置（baseStrategy 委托插件），不执行任意策略逻辑、不复制策略实现。
- strategyParams 白名单为回测可运行参数（不含受控键 strategy/profileId/profileFingerprint/
  params/strategySpecId）；未知键/非标量/非有限数拒绝。

## E7 多策略回测 `strategySpecIds`

- `POST /api/backtest/multi` 支持 `strategySpecIds`（逗号分隔 1–8 个 StrategySpec id；去重后执行，
  原始条数 >8 / 空 → 400）。与显式非空 `strategies`、单数 `strategySpecId` 互斥（同时传 → 400）。
- submit 时逐个解析：`runService.resolveSpecParams(specId, runtimeOverrides)`（overrides 为本次
  请求运行参数 start/end/capital/warmupDays/回测旋钮；出现受控键 strategy/profileId/
  profileFingerprint/params → 400）+ `resolveProfile(resolved)` 固定 `PinnedProfile` 快照；
  未知 spec/非法参数/画像校验失败均在创建 job/登记 usage 之前 IAE→400。运行中修改 spec/profile
  不影响已提交 job（每 plan 保存 specId/baseStrategy/params/pinned 快照）；无 profile 的 spec
  也可运行（pinned=null）。
- Job 新增 `strategySpecIds`（普通 strategies 模式为 null）；顶层 `profileId/profileFingerprint/
  profilePin` 仅在 spec 模式且所有 plan 共享同一 profile pin 时填写（不同/无 profile 则 null）。
- Phase 1 面板预热按各 plan 的 baseStrategy scoreRefreshInterval 取并集；Phase 2 逐 plan 调
  `executePinned(plan.params, plan.pinned)`（不登记 sync），`serializer.persist` 成功后才登记
  historical usage `backtest:<jobId>:<specId>`（失败不登记）。
- `StrategyResult` 新增 `strategySpecId`、`baseStrategy`、`profilePin`（spec 模式 `strategy=specId`、
  `baseStrategy`=插件 id；普通模式三者为 null）；结果文件仍含 `BacktestResult.profilePin`。
- 普通 `strategies` 插件列表模式行为保持（单 pin、usage `backtest:<jobId>:<strategy>`）。
- `MultiBacktestHandlers.Submit` 转发 `strategySpecIds`（query 重复键取最后一个 / JSON body 补齐）。

## E8 版本化与生命周期

- `StrategySpec` 末尾新增 `version`（≥1）与 `status`（`DslStatus`）；保留 11 参构造（默认
  v1/DRAFT）；旧文件 `fromMap` 缺字段默认 v1/PUBLISHED；`toJson` 含 version/status wire；
  提供 `withVersion(int)` / `withStatus(DslStatus[, now])`。`fromMap` 严格校验字段类型（错误类型
  → null → HTTP 400）。
- 存储：新写走 `strategies/{id}/v{version}.json`（0600 原子写）；读取兼容旧
  `strategies/{id}.json`（视为 v1/PUBLISHED；不强制迁移，新目录优先）；旧版本被状态转换时
  新状态写入新目录（旧文件保留但被新目录遮蔽）；purge/delete v1 时同时清理旧单文件。
- `create`：v1 DRAFT；重复 id（任何版本）→ CONFLICT；不登记 active。
- `update(id, spec)`：最新为 DRAFT 原地更新该版本；否则新建下一版本 DRAFT（原 PUBLISHED 不变）；
  `createVersion(id, spec)` 显式新建下一 DRAFT。
- `get(id)` 最新版本、`get(id, version)` 指定版本、`versions(id)`、`list()` 所有版本（id+version 升序）。
- `publish(id, version)`：仅 DRAFT→PUBLISHED；同 id 其它 PUBLISHED 自动 DEPRECATED（单 published）；
  原子写状态并同步 active usage 到新 published 的 profile custom refs（失败按快照恢复所有文件，
  返回 STORE_ERROR）。
- `retire(id, version)`：PUBLISHED/DEPRECATED→RETIRED；退役当前 PUBLISHED 清 active usage；
  usage 同步失败回滚文件。
- `delete(id)`：仅删最新 DRAFT（未知 id 404/NOT_FOUND；最新非 DRAFT → INVALID_ARGUMENT→400）；
  `delete(id, version)` 删除指定 DRAFT 版本；usage 失败恢复文件。
- usage：仅当前 PUBLISHED 版本的 profile custom refs 以 `strategy / strategy:<id>` active；
  publish/retire/delete 后同步；同 id 只反映当前 published（create/update draft 不改变 active）。
- 回测解析：`resolveBacktestParams(specRef, overrides)` 中 specRef 支持 `id`（默认最新 PUBLISHED）
  或 `id@N`（必须 PUBLISHED）；未知/无 published/版本非 PUBLISHED/受控覆盖（strategy/profileId/
  profileFingerprint/params）→ IAE→400。单策略 run/jobs 与多策略 `strategySpecIds` 均经此；
  job/多策略结果 `strategySpecId` 保留请求 ref（如 `e8v@2`），usage ref 为
  `backtest:<jobId>:<请求 ref>`。
- GC：系统属性 `strategy.gc.draftDays`(30) / `strategy.gc.retiredDays`(365)（负数/非法回落）；
  `gcPreview([nowMillis])` candidates：DRAFT 过期 → `delete`，RETIRED 过期 → `purge`
  （`{id,version,ref:"id@version",status,action,ageDays,reason}`，`counts:{delete,purge}`）；
  `gc(dryRun, actor)` dryRun 不改动返回 `{dryRun,candidates,applied:[],warnings,errors}`；执行删除
  vN 文件（v1 同时清理旧单文件）、写 `strategies/tombstones.jsonl` 与 `audit/strategies.jsonl`；
  tombstone/audit 写入失败进入 `warnings`，删除失败进入 `errors`，dry-run 与 applied 清单一致。
- 审计：`auditFile()` = strategies 同级 `audit/strategies.jsonl`（root 无 parent 时 root/audit/...），
  0600 JSONL；字段 `{action,id,version,status,oldStatus,newStatus,actor,ts}`，无源码；action：
  created/updated/version_created/published/retired/deleted/purged；追加失败 WARN。
- HTTP（AdminAuth.requireStrict；静态 `gc` 路由先于 `/{id}`）：
  `POST /api/strategies` 201 DRAFT；`GET /api/strategies` 全部版本；`GET /api/strategies/{id}[?version=N]`
  默认最新；`PUT /{id}` update 语义 200；`DELETE /{id}` 仅最新 DRAFT（否则 400）；
  `POST /{id}/versions`（body 可空/字段叠加最新版本，改 profileId/params 未显式给指纹时重算）201；
  `POST /{id}/publish[?version=N]`（缺省最新 DRAFT）200；`POST /{id}/retire[?version=N]`（缺省最新）200；
  `GET /api/strategies/gc/preview`；`POST /api/strategies/gc`（body 必须显式 boolean dryRun，否则 400）。
