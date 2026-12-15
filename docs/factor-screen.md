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
