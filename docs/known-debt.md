# 已知债务

> 记录已知但不阻塞当前正确性的工程债务。这里不是待办清单的替代；新增债务请写清触发条件、影响和退出条件。历史变更见 `CHANGELOG.md`。
>
> 最近更新：2026-12-23。

详见 [全仓架构审计与收敛（2026-12-23）](architecture-audit-2026-12-23.md) §3。

## 未决

- **MCP 审批语义不一致**：`MCP_APPROVAL=allow` 的 HEAVY 写工具在 preflight 被 HEAVY 闸门先挡；工具数 >100 时 `mcp_call_tool` 直调 `target.execute` 绕过 ToolRuntime 审批/守卫。触发：启用外部 MCP 写工具或工具数 >100。
- **诊断直调路径与运行生命周期**：batch/compare/report refresh 已带 evidencePack 但仍无 fingerprint/InFlight/Progress/统一账本；DiagnosisInFlight/ProgressRegistry/RunState 三套生命周期。触发：把诊断扩大到更多入口/并发。
- **ToolRuntime run 级状态为进程静态**：ABANDONED + resetRun 会影响并发 run，入口需手动 reset。触发：多会话/多入口共享 ToolRuntime。
- **策略装配/评分口径重复**：StrategyPlugin.create 死接缝，宿主按 id 猜参数，gates 在串行/批量/引擎硬编码；StockScore DTO 映射 4 处。触发：加第 6 个策略插件或评分字段前。
- **巨型类与生命周期**：ChatAgent / SchedulerModule / ScoringSignalProvider 等；后台 Executor 各自 new 且未托管；auth 在 handler 手写。触发：在这些文件加功能前先抽一个协作者/共享执行器。
- **低优先清理**：DocumentKnowledgeIndex 死 search/双 FTS、LlmTool 第二 DTO、CollectSettings 在 kernel、版本/toolchain 多份字面量、文档 API 路径门禁。


## 已清记录（2026-12-19）

- **B6 回测/缓存 P2**（`37eed4e3`）：成交模型补齐成交量/参与率上限与部分成交、主板 ST ±5%（20%/30% 板块保持）、历史印花税、`intendedCash`、极小持仓负净额保护；宇宙 coverage 在标定/调度/多策略结果显式输出，`scoringDates` 与 `panelTasks` 拆分；news/fundflow/sector 内容指纹，`loadScoreCache` 整文件严格校验并保留诊断字段，删除不校验 universe 的 `FactorPanelStore` 2 参 API；`BatchResult` PIT 严格抛错、`AiguSignalStudy` 保留 forward 尾部、行业历史与附件相关时区统一 Asia/Shanghai。新股无涨跌幅豁免因缺少可靠上市日数据源保守关闭。
- **D1 测试并行**（`49ca8b16`）：9 个模块显式 `junit-platform.properties` 关闭并行（`same_thread`）；清理全仓 `@ResourceLock` 与相关 import。
- **D2 环境变量沙箱**（`49ca8b16`）：新增 `scripts/test-clean-env.sh`（临时 HOME/XDG/TMPDIR、`env -i` 清 `HARNESS_*`/`FREEWAY_*`/`JENO_*`、保留工具链与全部 `GITHUB_*`、EXIT trap 清理、退出码透传），CI backend 改用该脚本。
- **D13 认证边界**（`49ca8b16`）：新增全局 `ApiAuthFilter` 覆盖全部 `/api/**`（loopback 信任本机 OS 用户；非 loopback 必须 `HARNESS_ADMIN_TOKEN` Bearer，env/`-D`/`config.json`）；非 loopback 无 token 启动 fail-fast 并关闭容器；明确单用户本地平台不引入多租户/注册登录。
- **附件 TOCTOU**（`49ca8b16`）：`ChatAttachments.load` 记录 `fileKey/size`；`extractText/imageDataUrl` 使用 NOFOLLOW 单次原子打开 channel + fileKey 校验 + 20MB 流式上限，拒绝 symlink/路径替换/超限；Javadoc 与 `docs/file-secret-boundary.md` 明确缩小窗口、不承诺抵抗同用户原地改写。

安全边界（单用户本地模型、网络暴露、文件/附件读取）见 `docs/account-boundary.md` 与 `docs/file-secret-boundary.md`。
