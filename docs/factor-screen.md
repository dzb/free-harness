# 自定义画像与因子筛选（E3）

## 画像存储

`factors/profiles/{id}.json`（0600 原子写），JSON `{id,name,weights}`：

- `id`：`[a-z][a-z0-9_-]{1,63}`；重复 → 冲突
- `name`：1–80 字符
- `weights`：非空；键为内置 Factor 名或 `custom:<id>@vN`；权重有限且非 0

## HTTP

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/factors/profiles` | 201/200 `{ok,profile}`；重复 409；非法 400（需 admin/loopback） |
| PUT | `/api/factors/profiles/{id}` | 200 更新；不存在 404；非法 400 |
| DELETE | `/api/factors/profiles/{id}` | 200 删除；不存在 404 |
| GET | `/api/factors/profiles/{id}` | 200/404 |
| GET | `/api/factors/profiles` | `{ok,count,profiles}` |
| PUT | `/api/factors/profiles/{id}` | 200 `{ok,profile}`；id 不存在 404；非法 400 |
| DELETE | `/api/factors/profiles/{id}` | 200 `{ok,deleted}`；不存在 404 |
| GET | `/api/screen/factor` | `profileId,date,minScore,limit[,params]` → `{profileId,date,matched,rows,scanned,scored,skipped,errors,dbRejected}`；`params` 为 JSON 对象查询串（扁平或按 ref），空/缺省空 map；缺画像 404；无数据/无该日面板 200 matched=0；date 不得晚于今天；minScore 有限 0–100；limit 1–100；非法 params（非法 JSON/非对象/null key/value/混用/未知 ref/DSL 校验失败）400 `{ok:false,error}` |

`rows` 按 score 降序，含 code/name/score/coverage/missing。统计字段让结果完整性可见：
`scanned`（扫描数）/`scored`（成功评分）/`skipped`（ST/流动性/因子不足/无身份）/`errors`（异常）/
`dbRejected`（数据库竞争拒绝）。既有 `/api/screen` 不变。

所有 profiles/screen 端点走 AdminAuth（loopback 放行）。create 用 CREATE_NEW 原子占位，
并发同 id 仅一个成功；update 覆盖已有文件，delete 幂等返回 404 语义。

## 评分（E5c-1：PIT 面板 + params）

`BatchScoreEngine.scoreAllCustom(maxStocks, profile, scorer, panels, params, asOf, cancelled)`
复用现有 K 线/基本面/流动性/ST 过滤：
内置 Factor 取 `StockFactors`，`custom:<id>@vN` **只读 `CustomFactorPanelStore` 在 asOf 当日的
PIT 面板**（不再使用 `FactorRunService.values` latest 指针，也不读其它日期）；每个 custom ref
按 per-ref effective params 计算 `panels.key(ref, refParams, "CN")` 并预取一次该日 map
（与 factor_run 写面板 key 同口径）。params 经共享 `CustomRefParams.normalize` 做形态判定
（扁平/按 ref/混用拒绝/无 custom refs + 非空拒绝）与逐 ref DSL 校验（`FactorDslParams`）。
缺失值不填 customValues，由 scorer 按中性 50 处理并计入 coverage/missing；结果按 score 降序。

`DefaultCustomScreenService(profiles, engine, scorer, panels)`：先 `CustomRefParams.normalize`
校验 params，再调 `engine.scoreAllCustom(0, profile, scorer, panels, normalized, asOf, () -> false)`；
自定义画像要求 coverage=1.0 才进入排名（partial 不参与），minScore/limit/stats 语义不变。
面板缺失（未跑 factor_run、params 未命中或非该日）→ 全部 partial 被过滤，matched=0 且 rows 空；
未知画像返回 null（HTTP 404 / 工具失败）；无 custom refs 但带非空 params → 400。

## 工具

`factor-run` 的 `screen_factor`（READ+HEAVY）接 `CustomScreenService` 5 参，参数
`profileId/date/minScore/limit[/params]`；`params` schema 为 object（扁平 `{w:10}` 或按
custom ref `{custom:fa@1:{w:10}}`，与 factor_run/回测同义），executor 将 JsonObject 转 Map
透传，非法转为 `INVALID_ARGUMENT`。no-arg 构造仅用于 schema 测试，执行返回 `NOT_CONFIGURED`。
工具面保持 89。

## E5c-1 筛选/批量评分接入 PIT 面板 + params

- `CustomScreenService.screen(profileId, date, minScore, limit, Map<String,?> params)` 为抽象；
  保留 default 4 参委托 `Map.of()`。
- `DefaultCustomScreenService` 构造改为注入 `CustomFactorPanelStore`（去掉 FactorRunService）；
  `BacktestModule` 注入已绑定的 `factors/values/panels` 面板存储。
- `BatchScoreEngine.scoreAllCustom` 新签名（唯一公共实现）：
  `(int maxStocks, CustomScoringProfile, CustomFactorScorer, CustomFactorPanelStore,
  Map<String,?> params, LocalDate asOf, BooleanSupplier cancelled)`；内部 `CustomRefParams.normalize`
  校验 profile/scorer/custom refs 可运行性/params（有 custom refs 但 panels null → IAE；
  无 custom refs + 非空 params → IAE）。
- params 解析口径统一走 `com.jujin.harness.app.factor.FactorParams.parse`（回测 run/jobs/
  submit_backtest、`/api/screen/factor`、`screen_factor` 共用）：null/空 → 空 map；接受
  Map/JsonObject/JSON 对象字符串；非对象/非法 JSON/null key/非有限数值 → IAE(400)。
  形态+DSL 校验仍唯一由 `CustomRefParams.normalize` 负责。
- `FactorLabAbility.whenToUse` 更新：验证通过的自定义因子经 factor_run 生成 PIT 面板后
  可参与筛选/回测，draft 不参与。

## 全市场运行（E5a）

- `factor_run`：codes 上限 6000（理论上限，全市场），日期不再上限；求值按 50 个交易日一批合并，
  `MarketFactorDataProvider` 的 bars/factorMaps/fins 为同步有界 LRU（条目上限 6000，字节上限分别为 1024/256/64MB，可配 `factor.run.*CacheBytes`；淘汰只影响命中率）；按 DSL maxWindow 裁剪回看窗口（无窗口因子默认 5 天）。
  `status.progress` 按批更新；取消逐批检查。
- 每天写 `factors/values/{runId}/{date}.json`；**仅全市场 run（未显式给 codes）**额外写自定义面板：
  `factors/values/panels/{sha256(key)}/{date}.json`（0600）。显式 codes 子集 run 不写 panel
  （避免 key 缺 codes 导致 partial 覆盖）。
- Panel key 在求值**开始前锁定**（版本/源码 hash/DSL/字段版本/params/universe/数据修订），
  求值后不再重算；取消/失败会删除本次已写 panel 日期。
- 面板写入失败 → run FAILED（values 文件保留，但 status/valuesOf 标记不可用）。
- `CustomFactorScreenRanker`：coverage≥阈值、score≥minScore、score desc；自定义画像要求 coverage=1.0。

## 回测评分（E5b）

- `CustomBacktestScoreService.scoreAsOf`：按 `asOf` 当日读取 `CustomFactorPanelStore` 面板
  （`params`/`universe` 与写入端同 key；universe 统一 trim+uppercase，空=CN）；未来/空
  `asOf` 拒绝；codes 去重、空元素拒绝；自定义画像中任一 custom ref 缺值或 scorer
  coverage<1.0 的 partial 行不进入排名；合格行按 score 降序，`limit>0` 截断。
- `ScoringSignalProvider` 新增 custom 构造（`customProfile/customScorer/customPanels[/customParams]`）：
  评分走 `CustomBacktestScoreService`，不消费内置权重/`BatchFactorPipeline`，并关闭持仓
  每日内置重算；缓存写 `outputs/score-cache/custom/{sha256(cacheKey)}.jsonl`。
- `cacheKey` 隔离 profile id/权重、ref 指纹（必须覆盖所有 custom ref 且非空）、params、
  universe、codes/limit（结果列表重载）、asOf、dataRevision；稳定 canonical + SHA-256；
  缓存文件名另带 `SCORE_CACHE_VERSION`。

## 画像指纹与回测入口（E5b-2）

- `CustomScoringProfileStore.fingerprint(profile)`：id + weights 稳定 SHA-256（64 位小写 hex，
  键序无关、不含 name）；`GET /api/factors/profiles/{id}` 200 响应增加同级 `fingerprint`。
- 新类 `com.jujin.harness.factor.score.CustomProfilePin`：`of(profile, registry[, params])`
  先 `CustomScoringProfileStore.validate`（id/name/权重合法、有限非 0、未知 Factor 拒绝），
  再校验每个 `custom:<id>@vN` 精确解析且状态 VALIDATED/PUBLISHED（缺失/DRAFT 抛 IAE 含 ref）。
  `params` 支持两种形态（不可混用）：
  - **per-ref**（key 全以 `custom:` 开头）：值为该 canonical ref 的覆盖参数对象，未列出的
    custom ref 默认 `{}`；未知 ref/非对象值 → IAE 含 ref。
  - **扁平**（不含 `custom:` key）：同一覆盖 map 作用于画像每个 custom ref；每个 ref 经
    `FactorDslParams.validate(artifact, overrides)`（与 factor_run 同一套 DSL 参数校验：
    未知参数/类型不兼容/缺参/范围/int 整数/窗口 1..250），任一 ref 非法 → IAE 含 ref 与原因
    （如 `custom 因子 custom:fb@1 参数非法: 未知参数: w`）。混合画像（有参 fa + 无参 fb）
    传扁平 `{"w":10}` 会 400，应使用 per-ref `{"custom:fa@1":{"w":10},"custom:fb@1":{}}`。
  覆盖参数只允许 JSON 标量（有限 Number/Boolean/String；NaN/Infinity、对象/数组拒绝）。
  规范化为 `paramsByRef()`（profile 全部 custom refs、key 排序、不可变深拷贝）；`toJson()`
  输出 `{profileId, fingerprint, params(per-ref, 无 custom refs 时 {}), weights,
  refs:[{ref,version,sourceHash,dslVersion,fieldRegistry,paramsHash,status}]}`；每项
  `paramsHash = CustomFactorPanelStore.paramsHash(该 ref 的覆盖 map)`（与 factor_run 写面板
  同 key 口径）；快照不可变深拷贝，toJson 返回新副本。`Create/Update` 画像响应也返回同级
  `fingerprint`。
- 回测入口：`/api/backtest/run` 与 `/api/backtest/jobs` / `submit_backtest` 支持可选
  `profileId` + `profileFingerprint` + `params`（与 `factor_run.params` 同义；接受 JSON
  对象或 JSON 字符串，空/缺省为空；形态为 per-ref 或扁平，见上；非法 JSON/非对象/null
  key/value/形态错误/DSL 校验失败抛 IAE→400；无 profileId 但给非空 params 也 400）。
  params 经 `CustomProfilePin` 规范化 per-ref 后透传到 provider
  `withCustomScoring(profile, scorer, panels, pin.paramsByRef())`，评分时每个 ref 用其
  effective params 调 `panels.key(ref, effectiveParams, universe)`（与 factor_run 写面板
  的该 ref 覆盖 map 一致）、pin `paramsHash` 与评分 cacheKey（per-ref 嵌套 map）。解析与校验在复权
  因子覆盖校验之前同步完成：
  画像不存在、指纹不匹配、只给指纹无 profileId、custom ref 不可运行均抛
  `IllegalArgumentException` → HTTP 400 `{error}`（不创建 job、不占 BacktestGuard）；
  工具返回 `ToolReply.error("提交失败: ...")`。校验通过后 provider 用
  `withCustomScoring(profile, scorer, panels, pin.paramsByRef())` 替换（保留逆击回补/周K确认/
  持仓每日评分开关；custom 模式 `warmPanels=0`），结果顶层写 `profilePin`（若设置）。
- job 提交时同步校验 `customScorer`/`customPanelStore` 已配置（缺失 IAE→400，不建 job
  不占配额）并 pin 住不可变画像快照（含 params，按 job id 保存），job 执行只用该快照，
  submit 后 PUT 修改画像不影响在途/已提交 job。
- `ScoringSignalProvider` 的评分缓存根目录每次按当前 `DataLayout.outputsDir()` 动态解析
  （无静态缓存目录字段），避免同 JVM 类先加载后与模块级沙箱切换冲突。custom 缓存文件名为
  `outputs/score-cache/custom/{SCORE_CACHE_VERSION}_{sha256(cacheKey)}.jsonl`；
  `cleanupStaleScoreCaches` 同时清理 `custom/` 下版本前缀不等于当前版本或缺失前缀的旧文件。
- `BacktestResult.withProfilePin(Map)`：非空时 `toJson()` 输出顶层 `profilePin`（深拷贝且
  内部快照不可变，toJson 每次返回新副本）；空/null/未设置不出现；保留 4–11 参兼容构造。
  成功回测写入的 `profilePin` 即 `CustomProfilePin.toJson()`，其中 `params` 为规范化 per-ref
  map，与 `refs[].paramsHash` 口径一致。
- 共享 DSL 参数工具 `FactorDslParams.convert/validate`（`com.jujin.harness.factor.dsl`）：
  `factor_run` 与自定义画像回测共用同一套参数校验/转换，避免漂移（bool 参数同样拒绝
  NaN/Infinity）。共享 `CustomRefParams.normalize(profile, registry, params)` 为所有 params
  入口的单一规范化实现（pin、scoreAsOf、provider 均经它做形态+DSL 校验）；`normalizeShape`
  供无 registry 的 cacheKey 使用（扁平与 per-ref 等价归一到同一 per-ref map，同 key）；
  无 custom refs 且 params 非空一律 IAE；不再保留绕过校验的公共 `paramsByRef` 重载。
- `CustomBacktestScoreService.paramsByRef(profile, registry, params)` 经共享 `CustomRefParams`
  做形态 + DSL 校验（服务/信号源共用）；`BacktestScoreRequest.params` 兼容扁平与 per-ref，
  `scoreAsOf` 用 `panels.registry()` 校验并按 ref 用 effective params 查面板；
  `ScoringSignalProvider` 内部 `customRefParams` 为 per-ref，覆盖 panels.key、refs 指纹、
  cacheKey 与 BacktestScoreRequest。

## E5c-2 自定义面板治理（统计/裁剪/清理）

- `CustomFactorPanelStore.stats()` → `{root, files, keys, bytes, firstDate, lastDate}`：
  仅统计合法日期 `.json`（`YYYY-MM-DD.json` 且日期可解析）；`keys` 为含至少一个合法面板文件的
  key 目录数；`bytes` 为这些文件总字节；目录缺失/无文件时 files/keys/bytes=0、firstDate/lastDate=null；
  非法/无关文件与 `*.tmp` 不计入。
- 并发保护（单 JVM 进程内；多进程共享数据目录不提供跨进程互斥，假设单实例部署）：
  - `ACCESS` `ReentrantReadWriteLock` 仅保护单次存储操作：`read/has/stats` 持读锁（短临界区可并发）；
    `write`、`delete` 持写锁（独占，彼此及与 read/cleanup 互斥）。
  - 长时活跃租约独立计数 `ACTIVE_LEASES`（`acquireSharedLease()` 不再占 `ACCESS` 读锁，避免
    read→write 升级死锁；close 幂等只减一次，调用方必须 try-with-resources）。factor_run 全市场
    run 全程、BatchScoreEngine 面板预取持租约；持租约期间其 writePanels/delete 只做短写锁临界区。
  - `stats()`/`cleanup()` 只扫描 root 下名称匹配 64 位小写 hex `[0-9a-f]{64}` 的 key 目录
    （`isKeyDirName` helper）；非 hex 无关目录内的日期 `.json`/陈旧 `.tmp` 一律不统计、不删除。
  - `read/write/has/delete` 对 root 有 NOFOLLOW 边界：root 为 symlink 或非目录时，`read` 返回空
    map、`has`/`delete` 返回 false、`write` 抛 `IllegalArgumentException`（root 缺失仍允许 write 创建）。
  - `cleanup`：`ACTIVE_LEASES>0` → 返回 `{skipped:"自定义面板正在使用中，跳过清理", maxBytes}`
    不阻塞不删；随后 `ACCESS.writeLock().tryLock()` 失败同样 skipped；拿到后 `DbActivityGuard.beginCleanup()`
    获取独立清理租约（不伪装回测运行、不抢 pending backtest；running/collecting/backtestPending/cleaning
    任一占用 → false → 释放写锁返回 `{skipped:"系统运行中或数据采集中，跳过自定义面板清理", maxBytes}`）；
    成功则持写锁+清理租约完成清理，finally 必 `DbActivityGuard.endCleanup()` + 写锁 unlock。
  - `DbActivityGuard` 新增 `beginCleanup()/endCleanup()/isCleaning()`：`begin()/beginCollection()`
    拒绝 cleaning；`beginAfterCollection` 等待时把 cleaning 视为忙；`isRunning()` 仍只表示回测运行。
- `CustomFactorPanelStore.cleanup(long maxBytes)`（best-effort，不抛）返回
  `{maxBytes, freedBytes, removedFiles, removedDirs, prunedDates, keptBytes, staleTempsRemoved}`：
  - 活跃租约>0、无法获得写锁，或 `DbActivityGuard.beginCleanup()` 失败（回测/采集/维护导入/
    待回测/另一清理占用中）→ 返回 `{skipped, maxBytes}`，不删任何文件；
  - 删除 `*.tmp` 中 mtime 早于 1 小时者（新 tmp 保留、无关文件不删）；
  - `maxBytes > 0` 时按**日期**从最旧日期起整日删除该日所有 key 的面板文件，直到 `keptBytes <= maxBytes`；
    `maxBytes <= 0` 不做容量裁剪（仍清理陈旧 tmp）；`prunedDates` 为有文件被删的日期数；
  - 删除空 key 目录（含原本为空的目录），**只删名称匹配 64 位小写 hex `[0-9a-f]{64}` 的 key 目录**；
    无关空目录与含无关文件的目录保留、不计 `removedDirs`，root 自身保留。
  - 遍历时 `stats()`/`cleanup()` 用 `NOFOLLOW_LINKS` 判断 root（root 为 symlink 时不遍历，stats
    空统计/cleanup 无操作）及 key 目录/文件，跳过 symlink（不遍历/不删除外部目标）；`freedBytes`
    仅计被删面板文件字节。
- HTTP `POST /api/admin/factor-panel/cleanup[?maxBytes=N]`（AdminAuth.require）：
  `maxBytes` 缺省取 `factor.customPanel.maxBytes`（缺省/负数/非数字回落 512MB，与启动 hook 共用
  `CustomFactorPanelStore.configuredMaxBytes()`）；显式 query 必须为非负整数（空白按 strip 后解析，
  `+5` 合法；负数/非数字/小数/空白 → 400 `{error}`）；结果含 `skipped` → 409 `{error}`；否则 200 返回 cleanup JSON。
- `GET /api/admin/factor-panel/status` 响应增加 `customPanels` = `store.stats()`（既有字段不变）。
- 启动 hook `backtest.factor-panel.cleanup` 在 `BatchFactorPipeline.cleanupPanels(maxBytes)` 之后调用
  自定义面板 `cleanup(configuredMaxBytes())`，记录 freedBytes/keptBytes/removedFiles；内置清理与自定义
  清理各自独立 try/catch（前者异常不跳过后者），失败仅 WARN 不影响启动；启动时若
  `MaintenanceGuard.active()`（维护窗口）则跳过自定义清理并记 INFO。`POST /cleanup` 在维护窗口
  返回 409 `{error}`（检查紧邻 `store.cleanup` 调用/启动 hook 调用前；与维护窗口切开之间仍存在
  极短 TOCTOU，`store.cleanup` 本身不感知 MaintenanceGuard，但通过 `beginCleanup()` 与正在
  运行的导入/回测/采集互斥，跳过时不会删除文件）。

## E5c-3 DSL 生命周期管理面

- `FactorDslRegistry`：usage 引用索引（`factors/usage/{id}.json`：`recordUsage/usage/usageReport/
  hasActiveUsage`）、审计 `audit/factors.jsonl`（0600 JSONL，只记 sourceHash 不写 source）、
  `gcPreview([nowMillis])`/`gc(dryRun, actor)`/`purge(dryRun, actor)`（保留期属性
  `factor.gc.*Days` 默认 90/180/365/730/730；retired/deleted → purge 写
  `tombstones.jsonl` 并删 artifact 文件、保留 registry tombstone）；`deprecate` reason 必填、
  `retire/delete` 有 active 引用返回 `IN_USE`。
- 引用登记：`CustomScoringProfileStore(root, registry)` create/update/delete 登记/清理 active
  `scoring-profile/profile:<id>`（fail-closed：写入前校验 refs，usage 失败回滚画像文件并抛可观测异常；1 参构造 registry=null）；回测
  submit/同步 execute 登记 historical `backtest-run`；全市场 factor_run 写面板后登记
  historical `factor-panel`。
- HTTP（AdminAuth.requireStrict，不新增 chat 工具，工具面仍 89）：`/api/factors`（列表/创建）、
  `/api/factors/{id}`、`/api/factors/{id}/usage`、`/api/factors/{id}/{publish,deprecate,
  restore,disable,retire}`、`DELETE /api/factors/{id}/draft`、`/api/factors/purge/preview`、
  `POST /api/factors/purge`、`POST /api/factors/gc`（dryRun 必须显式 boolean）；详见
  `docs/dsl-lifecycle.md` 第十三节。

## E5c-4 多策略回测画像贯通

- `MultiBacktestService.submit(params)`：先 `runService.resolveProfile(params)`（校验 profileId/
  profileFingerprint/params → 非法 IAE → HTTP 400，不创建 job、不登记 usage）；Job 固定保存该
  `PinnedProfile` 快照（含不可变 profilePin），所有策略执行共用同一 pin，运行中 PUT 修改画像
  不影响该 job。
- 每策略调用 `BacktestRunService.executePinned(p, pinned)` 执行，结果经
  `BacktestResult.withProfilePin` 落盘（multi 结果文件含 `profilePin`）；仅在结果落盘成功后登记
  usage 一条 historical `backtest-run / backtest:<jobId>:<strategy>`（失败不登记，active=false），无额外 sync 记录。
- Job `toJson` 增加 `profileId`、`profileFingerprint`、`profilePin`（无画像 null）；`GET
  /api/backtest/multi/{id}` 返回新字段。`POST /api/backtest/multi` 转发 `profileId/profileFingerprint/
  params`（query 或 JSON body；错误映射 IAE 400 / ISE 409 / 其他 500）。
- 单策略同步 `execute` 仍只登记一次 `backtest:sync-<uuid>`；job submit 仍只登记
  `backtest:<jobId>`；多策略按策略登记。
- 工具描述：`submit_backtest` / `BacktestAbility.whenToUse` 说明自定义画像 pin 参数；`factor-lab`/
  `factor-run` 说明 validated/published 因子经 factor_run 生成 PIT 面板供筛选/单策略及多策略回测；
  不新增 chat 工具，工具面保持 89。
