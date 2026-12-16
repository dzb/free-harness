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

- **现状**：仓库没有 `junit-platform.properties`，jeno 测试执行器按串行运行。只有
  `AgentAppSmokeTest` / `ChatTruncateSealTest` 标了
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
  `config.toml` / 数据库；billing 恢复后的 clean CI 不会复现本机问题。
- **退出条件**：统一测试沙箱夹具，覆盖全部会改变 `DataLayout` / `ConfigCascade` 输入的
  env；clean-env 命令纳入 CI。

### D3. smoke 在同一 JVM 启动两次完整 composition

- **现状**：`AgentAppSmokeTest` 为隔离 truncate 约定拆成两个 `@Test`，每个都启动 14 个
  模块的容器。当前串行安全；采集、限流、维护窗口等进程级静态量在两次 boot 间不会归零。
- **影响**：若未来任一 smoke 路径开始触网、采集或进入维护窗口，第二个 boot 会继承
  第一个的状态；测试时长也约翻倍。
- **退出条件**：需要覆盖这些路径时，为进程级静态量提供测试重置，或改为每次 fork 新 JVM。

## 会话历史 / journal

### D7. `recoverIncompleteRuns` 仍是 check-then-act

- **现状**：`ChatAgent` 先检查 `sessionRuns.active(sessionId) == null`，再扫描 journal 文件；
  两步之间新 run 可能刚创建 journal。
- **影响**：极小窗口内会把正在生成的 journal 当作上次中断恢复，追加一条重复的
  「上次运行中断」。
- **退出条件**：按 session 的 journal 锁，或把 active 检查下沉到
  `ChatRunJournal.start/recover` 的同一临界区。

### D10. HITL 挂起 run 的 journal 按已收尾处理

- **现状**：`ApprovalResponse` 不落 assistant 消息，`ActiveRun.lastAppendPersisted` 默认
  true，`finally` 会写 `end:closed`。
- **影响**：挂起前已流出的正文不会靠 journal 恢复；审批态由 `hitl-pending` 重建。
- **退出条件**：明确区分 `closed` / `suspended`，需要恢复挂起前增量时再实现。

## 会话 HTTP / UI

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
