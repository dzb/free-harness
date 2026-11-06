# 交接文档 — 2026-08-15（2026-08-22 增补）

> **2026-08-22 增补**：数据层完成 V2 架构升级（详见 `docs/data-layer-v2.md`）：
> ① CN 日线改为 raw + 复权因子表（腾讯 day 写入、qfq/raw 比值生成每日因子、
> 本地计算复权价、消费方显式 QFQ）；② 源收敛（移除 Mootdx/新浪财报死代码，
> 新增 hithink 龙虎榜/行情/日线替补，20 适配器）；③ 开放复权因子事件机制
> （`corporate_events` + `POST /api/data/factors/{code}`）；④ 行业数据接东财 f127；
> ⑤ HTTP 门面收敛为 AgentHttpClient 单类。测试 129 全绿。

## 当前版本

- Agent: `0.1.3`
- Freeway: `1.5.7-SNAPSHOT`
- 数据库: SQLite（`~/.free-harness/store/sqlite/harness.db`，WAL；2026-11-06 前叫 freeway.db，启动自动改名迁移；H2 旧库在 `store/h2/` 作只读备份）

## 工程命名

| 层级 | 名称 |
|------|------|
| Maven parent | `free-harness-parent` |
| 子模块 | `free-harness-{data,strategy,analyst,backtest,app,cli}`（数据层已四合为一） |
| Java package | `com.jujin.harness`（数据层包名不变：`com.jujin.harness.data.*`） |
| 数据目录 | `~/.free-harness` |

## 架构现状

- **数据层单模块**：`free-harness-data` 四合一（POJO/SPI + HTTP 客户端 + 存储 + 适配器 + 编排），旧 `data-model/client/store` 已删除
- **统一 HTTP 门面**：`com.jujin.harness.data.http.AgentHttpClient`（具体类单例；重试仅 IOException、charset per-request 经 `RequestOptions`、读超时挂 HttpRequest、限流由客户端调用）；`MootdxClient`(TCP)/`WebhookClient`(POST) 除外
- **K线口径**：CN 日线唯一写入方 = 腾讯 qfq（QFQ），熔断时对无 QFQ 基准代码回退 Baidu raw(NONE)；周/月线 100% 由日线派生；`adjust` 列显式建模，query 携带、混口径告警
- **限流**：腾讯 500ms+阶梯熔断(30s/120s/600s)、Baidu 500ms、Mootdx 500ms、东财 1s，`ratelimit.*` 可配置
- **JSONL 缓存**：串行写 + temp/rename 原子重写 + 幂等去重；SectorCache 按日期 upsert

## 已完成的主要工作

### 架构改造
- **数据目录重分类**：`runtime/` `logs/` `db/` `store/` `outputs/` `market/` 六层
- **统一调度器**：`SchedulerModule`，6 个 cron-like 每日任务
- **日志双写**：JUL FileHandler，10MB×30 轮转
- **守护进程**：`runtime/harness.pid` + shutdown hook
- **回测独立日志**：`BacktestLogger`

### 2026-08 数据层重构（本交接周期）
- **模块合并**：data-model/client/store 四合一 → `free-harness-data`，根 pom 6 模块；JPMS split package 消除
- **HTTP 双栈统一**：`DataUtils.HTTP` + `HttpGateway` → 单一 `HttpRequester`/`AgentHttpClient`，15 个客户端迁移
- **数据口径治理**：`KLineBar.adjust()` 全链路（query/batchQuery 返回 adjust）；backfill 三条 NONE 路径加 QFQ 基准守卫；`DataBackfillService` 复用 `TencentKLineClient`（不再内联裸 HTTP）
- **限流纪律**：东财三客户端（FundFlow/Fundamentals/News）接入 `EmRateLimiter`；`TencentQuoteClient` 接入腾讯熔断
- **坏值治理**：Baidu/Tencent K线解析坏价行跳过（不再转 0 落库）
- **存储加固**：JSONL 滚动重写改原子替换；SectorCache 去重；Consensus/Announcements 幂等；WatchlistStore 原子写；`KlineStore` SQL 参数化 + `(market, trade_date)` 复合索引
- **并发修复**：`DataSession.computeResolved` 原子合并（消除重复 live fetch）；`DataFeed.collect` 超时真实生效；JSONL executor submit 防护
- **死代码删除**：`FuyaoClient`（源 403/404，概念由东财 `ConceptBlocksAdapter` 接管）、`SignalDataClient` 6 个死方法、`EmRateLimiter.slowdown`
- **HK/US 周月线**：`PeriodKlineDeriver` 支持任意市场，Sina/Yahoo adapter 落库后自动派生
- **回填断点续跑**：`PhaseProgress.doneCodes` 按代码记录，崩溃后跳过已完成
- **测试**：新增 12 个（SectorCache 去重/原子重写、Consensus/Announcements 幂等、KlineStore adjust 参数化/注入安全等），data 模块 100 个测试全过

### 回测结果（2025-01-01 → 2026-07-22，H2 数据库）

| 策略 | 收益 | Sharpe | 回撤 | 交易 |
|------|------|--------|------|------|
| VALUE | +47.42% | 1.27 | 12.35% | 14 |
| GARP | +53.76% | 1.57 | 13.09% | 45 |
| MOMENTUM | +149.94% | 1.71 | 25.92% | 153 |

## 踩过的坑——绝对不要再踩

1. **不要用 sed 批量改路径后不编译验证**——上次漏了 5 个文件，路径后缀不匹配导致 sed 静默跳过
2. **不要从 aigu 分支合并代码**——那是独立的选股评分策略实验分支，SQLite + 新因子，和 main 的 H2 体系不兼容
3. **CLI 不要直接引用 `backtest` 模块**——跨模块依赖阻断，只能内联
4. **不要相信 `mvn exec:java` 能用最新代码**——必须 `mvn install` 后再 `java -jar`
5. **模块合并时不要用 `git mv` + `rm` 组合**——rename 后 rm 会丢未提交改动；先 `git status` 确认，恢复用 `git checkout HEAD -- <路径>` 精确恢复
6. **freeway-db 的 H2 是 test scope**——合并进新模块后要在 pom 显式补 h2 test 依赖，否则"无合适驱动"

## 下一步建议

1. **DataReadinessChecker 接入诊断** —— 目前仅 `/api/data/readiness` 报表，诊断不消费；若要做需先定门禁策略（阻塞 vs 降级），当前多级软降级已兜底
2. **派生周/月 amount 聚合** —— 目前周/月线 amount 恒 0（日线新数据腾讯无 amount 也是 0），依赖金额因子失真
3. **新鲜度感知交易日历** —— 长假后全市场误判陈旧全量重采；静态表只到 2027
4. **K 线采集可靠性** —— 腾讯 qfq 全量重采正确但慢；如源恢复稳定可考虑增量尾部+定期全量
5. **测试补充** —— `free-harness-backtest` 测试仍偏少；CLI 无测试
