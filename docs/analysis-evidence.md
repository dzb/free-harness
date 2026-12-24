# 诊断量化证据包（AnalysisEvidencePack）

> 状态：P0 证据包 + ReportV2 → P2 历史条件基准全部已接入（2026-12-23）。DuckDB 分析层
> 当前只负责读取加速；本模块把它和评分因子固化为**宿主计算的证据**，LLM 不负责重算数字。

## 为什么

此前的 `EvidencePrior` 只汇总 7 个分析师的文字情绪与置信度；真实的价格、因子贡献、
覆盖率与数据快照时点并没有一个统一的可审计载体。Factor DSL / DuckDB 引入后，可以
把宿主已经能确定计算的数值先固定下来，再交给 PM 与报告层解释。

## 数据契约

`com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack`（schema
`analysis-evidence-v1`）在每轮诊断开始前生成：

| 字段 | 说明 |
|---|---|
| `asOf` / `style` / `code` | 证据时点与诊断风格 |
| `snapshotId` | 对 code/asOf/style/分数/贡献/覆盖率/flags/横截面/自定义因子/条件基准生成的 SHA-256，不含 manifest 导出时间戳，可复现 |
| `compositeScore` | 当前风格对应评分的综合分（quant → AIGU profile） |
| `coverage` | 当前评分画像的可用权重占比 |
| `dimensionScores` | technical / fundamental / sentiment / flow / valuation / value / momentum / garp / aigu / entryTiming |
| `factorContributions` | 当前风格的因子贡献点（来自 `StockScore.factorContributions()`） |
| `missingFactors` / `flags` | 缺失因子、low-coverage、score-unavailable、analytics-manifest-* 等 |
| `analyticsGeneratedAt` | DuckDB manifest 的生成时间，报告可显示数据快照新鲜度 |
| `crossSection` | DuckDB 最新 ~30 个交易日的收益横截面：个股 5/20 日收益、全市场及同行业 20 日分位、市场中位/上涨占比/P90-P10、同行业样本数；缺数据时显式 flag |
| `customFactors` | 已发布/已校验 Factor DSL 因子在 `panelDate`、默认参数（空 params）自定义面板中，该股的 0–100 值及截面分位；带 ref/name/status/sourceHash；读 custom_factor_panel Parquet（失败回退原 JSON） |
| `conditionalBaseline` | HS300 近 5 年日线的历史条件基准率：当前 20 日收益所处分位（五档）、匹配日样本、未来 20 日收益上涨概率/中位/P25/P75、无条件下同项；带 small-sample / overlapping-windows / multiple-conditions-tested flags |

`flags` 不是错误：`analytics-manifest-missing` 表示未能确认 DuckDB 分析层 manifest（不等于评分来源改变）；
`score-engine-unavailable` 表示宿主的评分器没有装配（最小测试容器）。任何证据缺失都
必须显式标记，不能以 0 分或空白伪装成完整证据。

## 流程

```text
DiagnosisRunService
  → AnalysisEvidenceService.build(code, market, styleId)
      → BatchScoreEngine.scoreStock(...) + DuckDbAnalyticsReader.manifestSummary()
      → AnalysisEvidencePack（snapshotId 固定）
  → DiagnosisGraph / PmLoopDiagnosis
      → FlowContext.ANALYSIS_EVIDENCE → PM 最终 prompt 的「系统因子证据」段
  → DiagnosisResult.evidencePack
      → /api/analysis JSON / SSE result.evidencePack
      → JSONL 历史（evidencePack 字符串，老记录可为空）
      → ReportGenerator HTML「因子证据包（宿主计算）」
```

LLM 的引用规则写入 prompt：以上是宿主固定证据，不是最终结论；引用时保留数值，
不得自行重算或补造未列出的因子。

## ReportV2 结构化档案

`DiagnosisReportV2`（schema `diagnosis-report-v2`）是 `DiagnosisResult` 的核心字段结构化视图
（不含 analystReports 全文、stockInfo 等正文）：

- `key_factor` / `invalidation` / `confidence_basis` / 每条 `assumption` → 独立 `claims[]`；
  仅当证据包有数值证据（`compositeScore` 有限）时才引用 `evidence:<snapshotId>`；
  无证据包标 `no-evidence-pack`，空/降级证据包标 `evidence-unavailable` 且不挂引用。
- `dataQuality` 带 coverage、missingFactors、flags、analyticsGeneratedAt，以及
  `claims` / `claimsWithEvidence` 两个计数，便于判断报告是否“有证据支撑”。
- `GET /api/analysis/{code}/report?format=json`（也可写 `format=v2`）返回该 JSON；
  不带 format 时保持原 HTML 渲染契约。

当前 claim 引用是**快照级**引用（同上证据包），不是对某一条因子数值的细粒度引文；
`claimsWithEvidence` 目前等于 claim 总数减去空 claim。细粒度 `claim → factor/evidence id`
和情景表仍是下一阶段。

## 历史条件基准率（P2）

`AnalysisEvidenceService.buildConditionalBaseline` 只读 `kline_index` 的 HS300 近 5 年日线：

- 用过去 20 日收盘收益把历史交易日按分位分成五档；
- 当前交易日的 20 日收益所在档为条件，统计同档历史日「未来 20 日收益」的
  上涨概率/中位/P25/P75；
- 每个历史日的分位桶只用**截至该日的扩张窗口**计算（不用全样本，避免前视）；
  同时给出无条件对比；`conditionTests=5`、`overlapping-windows`、样本 <30 时
  有 `small-sample` flag。横截面只纳入最新数据日有 bar 的股票，旧停牌收盘不进分位。
- 这是**指数基准率**，不是个股条件概率，也不是因果结论；历史窗口重叠时不要把它
  当作独立试验数量。数据不足时返回 null 并写 `conditional-baseline-unavailable` flag。
- `conditionalBaseline` 纳入 snapshotId、prompt、JSON 与报告持久化。

## 诊断 outcome / 校准账本

`DiagnosisMemory.calibrationLedger(limit)` 汇总当前 memory 与归档
`calibration-history.jsonl` 的已复盘（resolved）条目（按 ticker/style/date/decision/rawReturn
去重）：

- `sampleSize` / `validReturns` / `directional` / `wins` / `losses` / `holdCount`
- `accuracy`（BUY/SELL 方向命中率）、`avgConfidence`（0–100）、`calibrationError`（两者差的绝对值）
- `brierScore`：把 confidence/100 当作**所报方向命中概率**的 Brier 分数
- `confidenceBuckets[]`：按置信度分档的样本、胜负数、命中率、平均置信度
- `byStyle`：同结构按 investStyle 分组
- `recentOutcomes[]`（最多 500）：含 ticker/date/decision/confidence/rawReturn/alphaReturn/holdingDays/directionHit
- `caveats`：样本非随机、holdingDays 不固定、HOLD 不计方向胜负

HTTP: `GET /api/memory/calibration?limit=100`。返回字段 `accuracy`/`calibrationError`/
`brierScore` 为 0–1 小数，`avgConfidence` 为 0–100；空样本对应字段为 null。

DuckDB：`scripts/analytics_export.py` 的 `diagnosis_outcomes` 输出数据集从
`HOME/diagnosis/memory/*.json` + `calibration-history.jsonl` 读取，**排除 pending**、去重，
按 `year` 分区；字段含 ticker/invest_style/market/date/decision/direction/confidence/position/
raw_return_pct/alpha_return_pct/direction_hit/holding_days。原文件仍是真源。

## 当前边界（下一阶段）

- ~~`percentile/industryPercentile/change20d`~~ **已完成（价格维度，2026-12-23）**：
  `AnalysisEvidenceService` 经 `DuckDbAnalyticsReader.recentDailyCloses(30)` +
  `industrySnapshotAt(asOf)` 计算 20 日收益的全市场/同行业百分位与市态（中位、上涨占比、
  P90-P10）；样本 <20（行业 <5）时不造假分位并写 flag。尚缺因子维度（如 ROE/估值）
  的全市场分位与 20 日分位变化（`change20d`）。
- 细粒度 claim → 因子/evidence_id 引用、情景表、上一份报告 diff：下一小步。
- `factor_validate` 的 forward-return 研究证据：已支持可选 `horizons`（1..120）并返回
  RankIC/ICIR/正IC占比、5 分层均值与 top-minus-bottom、top 桶换手、年度 IC 稳定性和
  `tests`/多重检验 caveats；默认不计算。尚无样本外验证/交易成本/涨跌停约束；
  `valid=true` 仍不代表预测有效。
- ~~自定义因子（Factor DSL）进入 `AnalysisEvidencePack`~~ **已完成首版**：
  `buildCustomFactors` 枚举 `published` / `validated` 因子，在最新横截面日期用**默认
  参数（空 params）**的 `CustomFactorPanelStore` 面板读该股值并算同日期截面分位；
  只收录在面板中找到的因子，不虚构。非默认 params 的面板暂无法枚举（key 不可逆）。
  证据最多保留 30 条（published 优先），超过时 flags 加 `custom-factors-truncated:<total>`；
  单因子读取异常加 `custom-factor-error:<ref>`，不影响其它因子。
- `pm-loop`（quick）已把同一证据 pack 的紧凑文本放在首条 user message（4,000 字符上限，动态内容不进 system prefix），工具循环前可见；仍以 `withEvidencePack` 附着完整结构化 pack。
- 批量诊断 `/api/analysis/batch`、`/api/compare`、报告 `?refresh=1` 统一经
  `DiagnosisRunService.runFresh`：由 service 构建 evidencePack、做 InFlight/Progress/指纹、落账本；
  `buildSafe` 异常时返回 null（不中断诊断，记录 no-evidence-pack）。这三个 fresh 入口现在
  都会写入诊断账本（compare/report refresh 的行为变化）；batch 今日跳过口径与工具 batch 共用
  `DiagnosisTodayPolicy`（quick 只认 pm-loop，正式只看 FORMAL，任意风格，失败不算）。
- 仅剩**历史回测 date 直调 `DiagnosisGraph`** 的路径没有本轮 PIT evidencePack（不会把今天
  的分数冒充历史）；后续用诊断时点的 PIT 评分生成。
