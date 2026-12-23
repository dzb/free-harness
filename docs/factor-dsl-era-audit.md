# Factor DSL 引入以来全面审计（2026-12-23）

> 审计范围：`2735f5dd^..32ef63b4`（Factor DSL 规范起点到分析内容增强 P2 合并），
> 共 78 个非合并提交、566 个变更新增/修改文件；随后把本轮收敛修复一并纳入。
> 方法：`git diff`/`git show`，按 Factor DSL 核心、DuckDB 分析层、最新诊断/组合证据
> 三条线只读审计，再做全量编译/测试、研究脚本回归与结构门禁。

## 已修复并验证

| 级别 | 问题 | 本轮处理 |
|---|---|---|
| 高 | 没有任何生产路径能把 draft 因子变成 validated：`markValidated` 无调用者，`factor_validate` 只读，整条 factor_run/画像/回测链路只靠测试直调可达 | 新增 `POST /api/factors/{id}/validate`（AdminAuth）→ `FactorDslValidationService.validateAndMark`；仅 DRAFT 可试，`valid=true` 且覆盖率≥60% 才 `markValidated`，记录 validationId；`factor_validate` 保持只读；补服务级晋升测试与 HTTP 路由 smoke |
| 高 | DSL 基本面按 `queryRows` 最新修订过滤可见日，忽略 `observed_date`，历史回测会读到未来更正 | `DuckDbAnalyticsReader`/`FundamentalsStore` 新增 `queryRowsAllRevisions`；`MarketFactorDataProvider` 按 `observed_date` → `publish_date` → report+90d 与 `BatchFactorPipeline.historyLines` 同口径选当时最后可见版本；补同报告期两修订回归 |
| 高 | `AnalysisEvidenceService` 用无 Database 的 DuckDB reader；auto 模式对非输出数据集不校验源表指纹，可能静默读旧 Parquet | `Database` 经 DiagnosisModule provider 注入，crossSection/conditionalBaseline 改用 `fromEnvironment(db)` |
| 高 | 条件基准率用全样本分位给历史日分桶，含未来数据（前视） | 改为扩张窗口逐日分位标签（`expandingQuintiles`）；补 prefix vs full 的稳定性测试 |
| 高 | 不可用证据包（composite=null）仍被 ReportV2 挂在 claims 上，`claimsWithEvidence` 误计 | `AnalysisEvidencePack.hasUsableEvidence()`；不可用时 refs 为空、snapshot 为空、加 `evidence-unavailable`；补测试 |
| 高 | 横截面用停牌/缺最新 bar 股票的旧收盘算 5/20 日收益；行业快照用今天而非行情日期 | 只纳入最新数据日有 bar 的股票（旧 bar 计入 `cross-section-stale-bars-excluded`）；行业快照按 latest 数据日取；补测试 |
| 中高 | snapshotId 含易变 `analyticsGeneratedAt`、不含 flags；`unavailable` 不同原因 hash 相同 | seed 去导出时间戳、纳入 flags；不同 flags 生成不同 id、同数据重导 id 不变，均为 display metadata 不参与身份；补测试 |
| 中高 | JSONL `parseEntry` 白名单漏 `assumptions`，ReportV2 HTTP 路径的 assumption claims 永远为空；orchestration/failedNodes 也丢 | 白名单加 assumptions；`ReportHandlers.fromRecord` 用 21 参恢复 assumptions/orchestration/failedNodes；补存储和 report 测试 |
| 中高 | 组合归因在无行情时静默用成本价当市值，method 仍写 by_market_value | `Holding` 加 `priceSource`（quote/cost）；归因加 `market-value-at-cost:<code>` flag 与文档 |
| 中 | 组合 factorAttribution 按有符号值降序，文档写“按绝对值” | 改按 `abs(contribution)` 降序；补负贡献主导测试 |
| 中 | 无评分持仓返回 compositeScore=0/coverage=0，伪造 0 分 | 改为 null + `no-scored-holdings`；补测试 |
| 中 | 自定义评分缓存 key 不含 strategyId，`excludeBse` 不同策略共用缓存 | cacheKey 加 `|sid=<strategyId>` |
| 中 | 全市场 factor_run 完成后 `run.values` 永久驻留 `runs` map | values 已落盘后清空内存矩阵，`valuesOf` 走磁盘；避免多次运行累积 |
| 中 | `ts_rank` 把当前值排除后用 `(equal-1)/2`，全同值/递增/单值均错 | 改 `(less + equal/2)/(n-1)`，n=1 返 0.5；补四组断言 |
| 中 | bool/category 可作为 value 通过静态校验；`if` 两分支类型不限 | value 必须 NUMBER；if 分支必须同类型；补 TYPE_ERROR 测试 |
| 中 | 参数默认值不做范围校验（如 `w:int=500 [1,250]` create 成功但 validate 永败） | `FactorDslChecker.collectParams` 校验默认值在声明范围内；补测试。另删重复 `requireBool(t,"not")` 调用 |
| 低 | 35 个已改动 Java 文件的未用 import；`MINUTE_PERIODS` 和 docs 有重复行 | 清理；research/Java 构建均验证 |

## 文档与契约收敛

- `docs/analysis-evidence.md`：状态从“P0 第一版”更新为 P0→P2；修正“lossless”措辞（不含
  analystReports 全文/stockInfo），补充 evidence-unavailable、扩张窗口、Brier 口径、
  批量/compare/refresh 直调无证据包边界与 snapshotId 定义。
- 数据集计数统一：读取型 18 + 导出账本 `diagnosis_outcomes` = 19；
  `docs/analytics-export.md`、`analytics-coverage.md`、`analytics-automation-plan.md`、AGENTS 同步。
- `docs/dsl-lifecycle.md`：记录新 `/validate` 路由与 validationId/report 尚未落盘现状；
  `docs/factor-dsl.md` 删掉“factor_create 每次新建版本”的错误承诺，如实写当前 id 冲突与无版本迭代入口。
- `docs/portfolio-factor-attribution.md`：更新 priceSource、cost flag、null 指标语义。
- CHANGELOG 的 P0–P2 标题统一为“分析内容增强（P0–P2）”。

## 尚未修复、已知且可定位的后续项

以下是本轮明确保留的债务（不隐藏、不当作已完成）：

1. **Factor DSL 版本迭代**：`createDraft` 对已存在 id 仍返回 CONFLICT，无创建 v2 入口（文档已如实）。
2. **registry.json 读路径损坏静默降级**：`get/list/gcPreview` 把 RegistryCorrupt 吞成 404/空列表/空候选；
   写路径才报 STORE_ERROR。（建议读路径返 STORE_ERROR/500 并补测试）
3. **`volume` 单位仍跨板块不一致**：688 为股、其他为手；DSL docs 写“手”，vwap 已用
   `Canonical.toShares`，volume 没有。（影响 rank/ts_mean(volume)）
4. **DuckDB 分析层残余**：`analytics.duckdb.dir` 只 reader 认、导出服务不认；`unknown` 数据集
   manifest 不触发自动修复；queryRaw 未用 `KLineStore.isValidBar` 过滤坏 bar；`factor_daily`
   reader 的 `factor>0` 过滤与 SQLite 回退不一致；`latestFetchedAt` 全修订 MAX 与最新修订不一致；
   `.old-*` 原子发布第二步失败不回滚；custom_factor_panel 文件名无效日期 Java 指纹与 exporter 不一致；
   预热预检失败不记 backoff。
5. **证据未接入的直调路径**：`/api/analysis/batch`、`/api/compare`、报告 `?refresh=1` 仍直调
   DiagnosisGraph，无 evidencePack（仅文档记录边界）。
6. **自定义因子证据**：单个 artifact 读取异常只 debug 跳过，无逐项 flag；published+validated 各
   list 上限 100，prompt/JSON 无总量上限提示。
7. **Factor DSL 校验证据仍为描述性**：未实现 forward-return IC、分层收益、换手与样本外验证
   （caveat 已明确）；`/validate` 的 validation 报告未按 validationId 落盘（仅响应与 artifact.validationId）。
8. **旧风险低优先级项**：重复 metadata 字段 parser 接受后写覆盖前写；`publish(deprecated)`
   未强制重新校验；registry 版本并发创建等需要单独设计。

## 验证

- `jeno build`：9 modules 通过。
- `jeno test`：9 modules，0 failed（diagnosis 196 passed；app 1273 tests / 1272 passed / 1 skipped）。
- `python3 -m unittest discover -s scripts/tests`：47 passed。
- `./scripts/check-structure.sh`：通过。
