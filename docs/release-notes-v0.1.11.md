# free-harness v0.1.11 发版说明

发布日期：2026-12-07

本版在 0.1.10 基础上开放对话内深度回填，并完成 0.1.10 变动面的审计打磨。

## 对话内深度回填

- chat 工具面恢复 `backfill_data`：支持单股或全市场、`since` 起点、按阶段补
  `kline_daily` / `fundamentals`；任务异步启动，断点续补。
- `backfill_data` 为写操作，必须经 HITL 审批；批准后才启动后台任务。
- 工具面新增只读 `get_job_status`，可查 backfill/rebuild 进度；触发后可继续对话。
- 现有 `DataBackfillService` 已具备 single-flight、进度持久化和暂停续跑，不需要额外
  Agent 会话级 Job 框架。

## 审计打磨

- 行业历史评分改为预加载 `asOf` 快照，避免逐股 SQL；行业历史继续写入
  `stock_industry_history`，研究脚本按日期回放。
- 成交时间按 `code@date` 缓存，减少分钟文件重复解压，并输出 `fillTimeCacheSize`。
- 空财报版本库不再误报 `completeHistory=true`。
- 回测结果 runId 清洗后全为非法字符时回退 UUID。
- `factor_exposure_report.py` 市场状态只查一次、规模分桶去除 O(n²)；删除死代码。
- 修正 chat 提示词轮数与 `CHAT_MAX_TURNS` 不一致；同步工具面计数（60）、
  行业历史存储说明和市值口径（估算股本 × 前复权价）。
- 清理 Java/配置文件的尾随空白。

## 0.1.11 后续补丁

- `get_job_status` 持久化 `requestedPhases`；未请求阶段显示 `not_requested`，不再把
  上一轮的 done 或本轮未跑的 pending 当成当前结果。
- 基本面全市场报告增加 `latestReportCovered/latestReportTotal/latestReportRatio`。
- 日线/财报缺口增加分类摘要：`internal/lateStart/withoutLatestBar` 与
  `missingQuarter/staleLatestReport`。
- 基本面接入东财可用域名并保留旧域名回退；常规回填检查最新报告期，避免“历史公告
  日期齐全但最新季报未采到”时误判完成。
- 基本面回填串行执行，避免 SQLite 跨线程事务冲突；取消后不再继续排队执行。
- 财报缺口按日线首笔交易日计算，上市前 pre-IPO 报告期不再算 missingQuarter；
  分页显式按报告期倒序，常规补数检测历史缺季并重取。
- 财报主接口为空时回退东财 F10 `RPT_F10_FINANCE_MAINFINADATA`；601059、
  601198、688121 已补到 2026-09-30。剩余 4 只无三季报：688613 明确无法按期披露，
  000016/002731/301139 为退市/停牌标的，当前源无数据。
- 新增 `batch_valuations`（2–20 只批量 PE/PB 分位与股息率）和
  `screen_fundamentals`（本地财报+收盘价筛低估值/成长/ROE/市值），chat 工具面 65 项；
  `batch_quotes` 兼容对象数组/逗号串，`batch_valuations` 兼容字符串化 JSON 数组；
  筛选工具描述补低估值/成长/筛选器关键词。
- 新增 `screen_strategy`（momentum/aigu 批量评分筛选）与 chat 内 `aigu_diagnose`；
  AIGU 候选需二次诊断确认，评分文件读取保留 coverage/缺项/贡献；自动回退最近评分日期并
  标记 staleDays；补 `docs/screen-strategy.md` 与 Agent 调用示例。
- TUI 新增 `/accounts` 列表、`/account <id>` 切换；提示符显示当前账号，`/pf`、chat、
  `/diag` 自动带当前账号并持久化 `TUI_ACTIVE_ACCOUNT`。
- 自选预警校验：新建/修改时拒绝方向与现价矛盾的参数（跌破价必须低于现价、
  升破价必须高于现价）；`list_watchlist` 对已有异常目标价（与现价方向/距离明显不符）
  显示警告，统计不属于自选名单的孤儿预警，并提示含 `lastDiagnosis=null` 或估值快照的
  注记可能过期。
- 旧 `alerts.json` 迁移不再对同 code 多目标 last-win：目标冲突的代码整条跳过并记录
  日志（000538 的 27 元错误预警即来自旧文件重复条目）；更新预警时同步刷新 created_at。
- 账号级独立会话：session meta 记 `accountId`，当前会话索引按
  `{userId}.{accountId}.session` 隔离；history/new/switch/delete 均带 accountId，
  TUI/Web 切账号直接加载该账号自己的会话，不再在发送时清空历史兜底。
- 对话新增 `tui_command` 只读视图工具：账号/持仓/预警/搜索/验证账本/健康/指标/角色/
  工具目录/状态/覆盖/记忆；动作命令继续用对应专用工具。
- 启动就绪 K 线门槛改为：老股票 ≥250 根（约 1 年），上市不足 1 年按自身历史 ≥120 根；
  修复次新股最早 K 线晚于 since 导致启动页长期 15/16。
- `/api/boot/status` 每只自选补充 `klineBars/klineRequired/fundamentalsYears/notReadyReason`；
  TUI 启动页、`/status`、`/setup` 逐只显示未就绪股票与具体原因（最多前 8 只），不再只报 `15/16`。

## 兼容与升级提示

- 版本号统一升级到 `0.1.11`（模块、前端、vendor 坐标）。
- 无破坏性 API/配置格式变更；新增工具字段为附加字段。
- 历史行业库与 0.1.10 数据兼容，启动时继续导入基线；面板 v7 继续有效。
- `v0.1.10` 标签保持不变，本版为新标签。

## 验证

- TUI 颜色收敛到 `TuiTheme`：默认 OpenCode 暗色语义色，支持 truecolor、
  256 色回退与 `NO_COLOR`；用户提示/工具名分色，正文用 emphasized 黄。
- TUI 新增 `/theme [opencode|classic]` 主题切换并持久化 `TUI_THEME`；classic
  恢复原有 250/110/117/255/238 配色。新增主题只需在 `TuiTheme` 增加 palette。
- TUI 用户输入与回复之间改用长分割线，不再显示 `agent` 字样；工具调用块前后
  也加分割线，减少正文与工具轨迹混淆；工具摘要移到正文后，避免摘要与正文无间隙。
- 全量后端测试：**1683 通过，0 失败，0 错误**。
- 结构检查：通过。
- 研究脚本自动化测试：**6 项通过**。
- `/healthz` 与 `/api/runtime/build-info` 构建后验证。
