# 已知债务

> 记录已知但不阻塞当前正确性的工程债务。这里不是待办清单的替代；新增债务请写清触发条件、影响和退出条件。历史变更见 `CHANGELOG.md`。
>
> 最近更新：2026-12-10。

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

### D4. 零泄漏断言只覆盖 4 个默认键

- **现状**：`AgentAppSmokeTest` 只比较 `freeway.db.url/username/password` 与
  `freeway.http.server.port`；没有对全部 `freeway.*` / `harness.*` 做集合比对。
- **影响**：其他配置键若被 provider 写入 JVM，当前断言不会发现。
- **退出条件**：启动前记录全部 `freeway.*` / `harness.*` 键，close 后比较键值集合。

### D5. CI 未在干净环境运行，billing 恢复后需补跑

- **现状**：GitHub Actions 因 billing 未启动，本线多个合并提交只有本机验证。推荐 clean-env：

  ```bash
  env -u HARNESS_APP_DIR -u HARNESS_CONFIG_DIR -u HARNESS_RUNTIME_DIR \
      -u LLM_API_KEY -u DEEPSEEK_API_KEY -u HITHINK_FINANCE_API_KEY \
      -u FREEWAY_DB_URL -u FREEWAY_DB_USERNAME -u FREEWAY_DB_PASSWORD \
      -u FREEWAY_HTTP_SERVER_PORT -u HARNESS_LIVE jeno test
  ```

- **影响**：本机缓存、env、真实配置可能掩盖只出现在干净 runner 的问题。
- **退出条件**：billing 恢复后，最近一轮 main 的四个 CI job 全绿，并将 clean-env 命令
  写入 contributor 文档。

## 会话历史 / journal

### D6. `persisted` 只表示主消息文件成功，meta 写入失败可能被吞

- **现状**：`ChatSessionStore.persistSession` 返回主消息文件 `writeForce` 的结果；
  `writeMeta` 失败只 WARN，`persisted` 仍可为 true。截断成功但 meta 失败时，附件窗口/
  记忆快照可能短暂不一致。
- **影响**：重启后消息文件与 meta 可能不同步；不会丢主回答，但可能保留旧附件/记忆快照。
- **退出条件**：`writeMeta` 返回结果并作为独立状态暴露，或把消息文件与 meta 做成可恢复的
  两阶段提交。

### D7. `recoverIncompleteRuns` 仍是 check-then-act

- **现状**：`ChatAgent` 先检查 `sessionRuns.active(sessionId) == null`，再扫描 journal 文件；
  两步之间新 run 可能刚创建 journal。
- **影响**：极小窗口内会把正在生成的 journal 当作上次中断恢复，追加一条重复的
  「上次运行中断」。
- **退出条件**：按 session 的 journal 锁，或把 active 检查下沉到
  `ChatRunJournal.start/recover` 的同一临界区。

### D8. journal 收尾用 `"end"` 子串嗅探

- **现状**：`ChatRunJournal.append` 通过 `line.contains("\"end\"")` 判断是否允许写收尾行。
- **影响**：delta 正文若包含 `"end"` 子串，收尾后的迟到写入可能绕过守卫（恢复时因
  `ended=true` 被忽略，影响主要限于审计文件）。
- **退出条件**：`append(line, force, isEnd)` 显式传事件类型。

### D9. 普通追加失败会留下待对账的 sidecar

- **现状**：普通追加落盘失败时保留被淘汰消息的 sidecar（消息仍在内存，后续成功快照会
  包含它）；孤儿 sidecar 依赖 `messages()` 的懒对账回收，有活跃 run/待审批时延后。
- **影响**：会话长期不落盘且一直有待审批时，`blocks/` 可能积累无主全文文件。
- **退出条件**：为 sidecar 增加周期性对账，或恢复后显式清理未引用文件。

### D10. HITL 挂起 run 的 journal 按已收尾处理

- **现状**：`ApprovalResponse` 不落 assistant 消息，`ActiveRun.lastAppendPersisted` 默认
  true，`finally` 会写 `end:closed`。
- **影响**：挂起前已流出的正文不会靠 journal 恢复；审批态由 `hitl-pending` 重建。
- **退出条件**：明确区分 `closed` / `suspended`，需要恢复挂起前增量时再实现。

## 会话 HTTP / UI

### D11. truncate 落盘失败时内存已截断、磁盘仍旧

- **现状**：`truncateFromWithResult` 失败后不回滚内存；HTTP 返回 `persisted=false`，
  前端提示「重启前若没有成功写盘，旧消息可能恢复」。
- **影响**：用户继续使用当前进程时看到截断后的视图；重启回到旧快照。
- **退出条件**：服务端在 `persisted=false` 时回滚内存并返回明确冲突，或前端提供重试/撤销。

### D12. 恢复标记写失败时删除 journal 会损失审计

- **现状**：恢复 sink 已落消息、但 `end:recovered` 写失败时删除 journal，避免重复恢复。
- **影响**：该 run 的审计记录丢失；消息本身保留。
- **退出条件**：将恢复消息与标记做成可重放的幂等事务。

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
