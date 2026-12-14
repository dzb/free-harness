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
