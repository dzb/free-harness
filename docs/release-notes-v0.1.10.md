# free-harness v0.1.10 发版说明

发布日期：2026-12-07

本版聚焦 **S1 财报版本回放、R2 历史行业与市值口径、B3 分钟级成交时间** 三项审计改进，并补齐相应的回归测试。

## S1 · 财报版本可回放范围与入口一致性

- `FundamentalsStore.replayCoverage()` 输出全市场可回放范围；新增单股重载 `replayCoverage(code)`。
- 回放范围包含 `replayFrom/replayTo`、版本数、覆盖代码/季度数与 `legacyRevisions`；结果 JSON 的 `dataAccessMetrics.fundamentalsReplay` 会带上该信息。
- 新增单股 `queryHistory`、批量 `historyLines`、面板冷读/暖读三条入口的季度版本与稳定因子对照测试，防止同季财报在两条路径中选择不同修订。
- 迁移前已被旧主键覆盖、同公告日的旧修订仍无法凭空还原；`legacyRevisions` 会明确提示历史不完整。更早版本需要外部历史档案。

## R2 · 历史行业落库与市值口径

- 新增 `stock_industry_history` 表，按 `(market, code, effective_date)` 保存行业分类，支持 `industryAt` 与 `snapshotAt` 按日期回放。
- 启动时导入旧 `stock_info_history.jsonl`，并把当前 `stock_info.jsonl` 的 `enrichedAt` 作为首次观测基线；行业变化时自动追加新记录。
- 研究脚本优先从数据库读取历史行业，JSONL 仅作回退。
- `ASSET_SCALE` 从账面净资产代理改为 **净利润/EPS 估算总股本 × 当日可用的前复权收盘价** 的市值口径；面板版本升至 `v7`。
- 由于总股本仍为估算值，输出与研究脚本明确标注“估算总市值”；更早于首条行业记录的分类仍回退当前缓存。

## B3 · 分钟级成交时间

- `MarketDataAccess.FillTime` 增加成交时间与来源；成交流水 `Fill` 增加 `fillTimeSource`。
- 有分钟线时优先取当日 M1 首根，其次 M5；没有分钟数据时回退 `MODEL_OPEN` 09:30。
- `Fill` JSON 同时输出 `fillTime` 和 `fillTimeSource`，研究/对账可区分真实分钟时间与日线模型时间。
- 分钟线只作为事后校验数据；缺失不会改变回测成交价或结论。

## 兼容与升级提示

- 面板版本从 `v6` 升至 `v7`；`ASSET_SCALE` 含义变化，旧面板会自动失效并重建，首次评分可能比平时慢。
- 行业库在启动时自动建表并导入缓存；首次启动会写入约 5,000 条行业基线记录。
- `Fill` 新增字段为向后兼容的附加字段；已有 JSON 读取方可忽略。
- 旧回测结果不会追溯补写 `fillTimeSource`，新运行的自成交流水才带分钟来源。

## 验证

- 全量后端测试：**1659 通过，0 失败，0 错误**。
- 结构检查：通过。
- 研究脚本自动化测试：**6 项通过**。
- 服务验证：`/healthz` 正常，`/api/runtime/build-info` 显示 `commit=b3298e96`、`dirty=false`。

## 涉及提交

- `3f6f82ff` / `a116ab05`：S1 回放覆盖元数据与 F6 分层暴露报告
- `17e25c98` / `eddff251`：行业历史落库与市值口径修正
- `c3741b5f` / `2ef39b9c`：行业历史当前缓存基线
- `ba68e6e5` / `0d25ae96`：成交流水记录分钟级成交时间
- `84a6b5cf` / `b3298e96`：单股、冷面板、暖面板季度版本与因子一致性
