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
| GET | `/api/screen/factor` | `profileId,date,minScore,limit` → `{profileId,date,matched,rows,scanned,scored,skipped,errors,dbRejected}`；缺画像 404；无数据 200 matched=0；date 不得晚于今天；minScore 有限 0–100；limit 1–100（非法 400） |

`rows` 按 score 降序，含 code/name/score/coverage/missing。统计字段让结果完整性可见：
`scanned`（扫描数）/`scored`（成功评分）/`skipped`（ST/流动性/因子不足/无身份）/`errors`（异常）/
`dbRejected`（数据库竞争拒绝）。既有 `/api/screen` 不变。

所有 profiles/screen 端点走 AdminAuth（loopback 放行）。create 用 CREATE_NEW 原子占位，
并发同 id 仅一个成功；update 覆盖已有文件，delete 幂等返回 404 语义。

## 评分

`BatchScoreEngine.scoreAllCustom` 复用现有 K 线/基本面/流动性/ST 过滤：
内置 Factor 取 `StockFactors`，`custom:<id>@vN` 从 `FactorRunService.values(ref,date)` 取；
缺失值按中性 50 并计入 coverage/missing；结果按 score 降序。

## 工具

`factor-run` 的 `screen_factor`（READ+HEAVY）接 `CustomScreenService`，参数
`profileId/date/minScore/limit`；no-arg 构造仅用于 schema 测试，执行返回 `NOT_CONFIGURED`。
工具面保持 89。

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
