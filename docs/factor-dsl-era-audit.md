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

## 后续关闭情况（按序 PR #214–#218）

- **PR #214 后端一致性/预热/原子发布**：统一 analytics.duckdb.dir 解析；unknown manifest 自愈；
  预检失败退避；queryRaw 复用 isValidBar；SQLite factor reads/coverage/anchor 统一 factor>0；
  latestFetchedAt 按最新修订；非法 custom panel 日期文件忽略；第二次 rename 失败回滚 + 孤儿恢复。
- **PR #215 registry fail-closed + volume**：get/list/gcPreview 损坏且不可重建抛 RegistryCorrupt（HTTP 500 store_error）；DSL volume 统一为股，FIELD_REGISTRY 升 2 且旧面板 key 通过 max(...,2) 失效。
- **PR #216 版本与校验账本**：新增 POST /api/factors/{id}/versions；validationId 内容寻址并落盘
  validations/<id>.json（0600），写盘成功后才 markValidated；GET /api/factors/{id}/validation。
- **PR #217 直接入口证据 + 自定义证据收敛**：batch / compare / report refresh 走 buildSafe 并传
  evidencePack；customFactors 单项异常 flag、30 条上限与截断 flag。
- **PR #218 研究证据**：factor_validate 可选 horizons → RankIC/ICIR/正 IC 占比、5 分层、top-minus-bottom、
  单调性、top 桶换手、年度 IC 稳定性；tests/caveats 明示样本内、多重检验与成本边界。

### 仍未做的低优先/研究边界

- parser 的 metadata 重复字段后写覆盖前写、`publish(deprecated)` 重新发布未强制重校验：
  仍需要单独设计（不阻塞当前单机单用户主链）。
- 历史回测 date 直调 DiagnosisGraph 的 PIT evidencePack 仍缺（不会把今天的分数冒充历史）。
- forward-return research 仍是样本内验证，无样本外/交易成本/涨跌停约束，未做多重检验校正；
  `valid=true` 不等于预测有效。
- 单机单用户多账户是明确边界：registry 进程内锁足够，不实现多进程分布式锁/tenant 隔离。

## 验证

- `jeno build`：9 modules 通过。
- `jeno test`（PR #218 后）：9 modules，0 failed（diagnosis 196 passed；strategy 320 passed；app 1278 tests / 1277 passed / 1 skipped）。
- `python3 -m unittest discover -s scripts/tests`：48 passed。
- `./scripts/check-structure.sh`：通过。
