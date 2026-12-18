# 已知债务

> 记录已知但不阻塞当前正确性的工程债务。这里不是待办清单的替代；新增债务请写清触发条件、影响和退出条件。历史变更见 `CHANGELOG.md`。
>
> 最近更新：2026-12-16。已关闭：D3–D12 中可在当前架构内收口的条目（E9）：
> D3（smoke 合并为单次 composition boot）、D4（全量 freeway.*/harness.* 零泄漏）、
> D5（CI 恢复 + clean-env 文档）、D6（meta 写失败独立可观测状态 metaPersisted）、
> D7（active 检查与 journal 恢复同临界区 ifIdle）、D8（显式 isEnd 收尾标记）、
> D9（run 收尾+读路径空闲时对账 sidecar）、D10（HITL 挂起写 end:suspended）、
> D11（truncate 失败回滚内存）、D12（recover 标记失败保留 journal 为 .marker-failed 不删审计）。
> 剩余：D1/D2（测试并行/环境变量沙箱）、D13（单用户认证层）及本地同用户 TOCTOU 边界。

## 测试环境与 CI

### D1. JUnit 并行默认关闭，`@ResourceLock` 只是防御性标注

- **现状**：仓库没有 `junit-platform.properties`，jeno 测试执行器按串行运行。部分测试
  （`AgentAppSmokeTest`、`ChatTruncateSealTest` 及 E3/E5–E8 若干新契约测试）标了
  `@ResourceLock(Resources.SYSTEM_PROPERTIES)`；全仓仍有二十多个测试类会改
  `harness.*`、`freeway.*`、`user.home` 等系统属性，部分用 `clearProperty` 而不是恢复原值。
- **影响**：一旦启用 JUnit 并行，未加锁的测试会与 smoke 沙箱交换属性，可能把测试写到
  真实数据目录，或读到真实配置。
- **退出条件**：启用并行前，先在 testkit 提供统一的「快照/恢复全部系统属性」扩展并给
  所有涉事测试注册；或明确规定并行关闭并删除误导性的锁。

### D2. 环境变量仍可影响不在 smoke 守卫内的测试

- **现状**：smoke 已拒绝 `HARNESS_RUNTIME_DIR`、`HITHINK_FINANCE_API_KEY`、
  `FREEWAY_DB_*`、`FREEWAY_HTTP_SERVER_PORT`。但 `HARNESS_CONFIG_DIR`、
  `XDG_CONFIG_HOME`、`user.home` 等仍会影响 `AppConfigLoaderTest` /
  `ConfigBootstrapTest` / `AdminAuthTest` 等既有测试；这些测试不在 smoke 的 guard 内。
- **影响**：开发者 shell 导出真实配置目录或数据库地址时，测试可能读到真实
  `config.toml` / 数据库；clean CI 不会复现本机问题。
- **退出条件**：统一测试沙箱夹具，覆盖全部会改变 `DataLayout` / `ConfigCascade` 输入的
  env；clean-env 命令纳入 CI。


## 回测/缓存剩余边界（B6 复审 P2）

- **成交模型剩余近似**：已补齐最低佣金 5 元、过户费 0.001% 双向、印花税仅卖与 `Enter.intendedCash`；仍无成交量/参与率上限与部分成交、未处理 ST ±5%/新股无涨跌幅、印花税不随历史日期切换。影响：大单/ST 回测偏乐观。退出条件：明确成交模型版本与契约后按需补齐并补流动性/ST 边界测试。
- **历史宇宙无快照区间**：`universe_history` 首个快照之前/断档日仍回退当前索引（WARN，非 PIT）；`StockInfoIndex` 对 `today-1` 走当前索引；`ParameterCalibrationService`/`SchedulerModule.runBacktest` 尚未 attach UniverseCoverage。影响：覆盖外区间不能宣称无幸存者偏差。退出条件：补齐历史快照/数据源，或回测入口统一显式拒绝/降级并附 coverage。
- **缓存指纹/诊断边界**：news/fundflow 目录指纹为路径+size+mtime（非内容哈希），同 size/mtime 替换不失效；每次评分日重算 taxonomy/industry/目录遍历有重复 I/O；`loadScoreCache` 仅要求至少一个核心分数字段存在、不还原 scoreCoverage/missingFactors/factorContributions；`FactorPanelStore` 2 参 legacy exists/load 不校验 universe（生产已全走 3 参）。影响：极端文件时间戳保留场景或缓存诊断字段缺口。退出条件：改为内容/版本号指纹、缓存摘要，收紧缓存字段契约并移除 legacy 2 参读路径。
- **剩余旧 QFQ/分类/宇宙/缓存边界**：`ScoringSignalProvider` 逆击/周K/持仓刷新、`ValueStrategy` counterStrike、`KLineMarketDataAccess.barsThrough`、`AiguEngine`、`BatchScoreEngine.scoreStock` 仍有无 asOf 的 QFQ query（多为比例型指标）；`BatchFactorPipeline` 对存量非 NONE bars 整只剔除（WARN）、`BatchResult` 缺锚整只剔除、`carryFactors` 吞查询异常；`KLineStore.hasBarOn` 零成交量 bar 仍视为可交易；`SectorHeatService` effectiveFrom UTC substring 可能提前 1 日、`ensureHistoryLoaded` 先置 loaded；`MultiBacktestService` 面板预热固定 lag=90；`ParameterCalibrationService`/`SchedulerModule` 未 attach UniverseCoverage；`loadScoreCache` 必填字段校验偏弱且不还原诊断字段；`FactorPanelStore` 2 参 legacy API 不校验 universe。退出条件：下一轮 A/B 组逐项迁移到 asOf 重载/严格失败语义并补齐指纹/覆盖契约。runStore 重启恢复已在 C/D 组补齐 result/strategySpecId/metrics 与 hash/路径降级。

## 产品/其他

### D13. 本地单用户模型没有真正认证层

- **现状**：`/api/chat/**` 由 `ChatAuthFilter` 限制 loopback 或
  `HARNESS_ADMIN_TOKEN`；`userId/accountId` 是会话归属标签，不是身份凭证。
- **影响**：反代把远程流量转到 loopback 时，需在反代层自行鉴权；多用户部署缺少登录/
  权限隔离。
- **退出条件**：引入用户认证、会话所有权和账户级授权。

## 附件路径 realpath 与 TOCTOU（D2d-3 复审）

- `ChatAttachments.userDir/load` 现以 attachments 根与用户目录的 **realpath** 校验/操作，
  拒绝用户目录 symlink；`extractText/imageDataUrl` 只接受 NOFOLLOW 普通文件。
- 仍存在的边界：check→use 之间父目录被同机同用户替换属 **本地同用户 TOCTOU**，
  不在进程内可完全消除（攻击者已具备本机用户写权限）。跨用户/远程不在此威胁模型内。
