# 工具边界：错误分类、只读重试、canonical 指纹

> P0/P1 Infra：把工具返回的“失败”从一句文本升级为可消费的类别，并让
> `ToolLoopGuard` 的契约错误层真正生效；同时修掉重复调用的指纹误判。
> 不改变审批语义，不重试写工具。

## 1. 问题

- `ToolRuntime` 在异常时固定把 `errorCategory="other"` 传给 `ToolLoopGuard`，
  而 guard 明确忽略 `"other"` —— 第 4 层“同工具同类契约错误”实际上从未触发。
- 工具失败没有统一类别：超时、网络、限流、参数缺失、鉴权、无数据都只是文本。
- `ToolLoopGuard.Call.input` 用 `String.valueOf(argsMap)`：同一组参数换个 Map 键序
  就变成不同指纹，重复调用识别会漏。
- 长轮询工具（`get_job_status` / `get_batch_status` / `get_backtest_job` /
  `get_diagnosis_progress` / `factor_run_status` / `task_wait` /
  `get_latest_diagnosis`）的重复是业务语义，却会被当成死循环。
- 只读工具遇到瞬时网络/5xx/限流没有一次统一重试；写工具也没有明确的“不重试”边界。

## 2. 错误类别

`ToolErrorKind`：

| 类别 | 含义 | 契约熔断 | 只读重试 |
|---|---|---|---|
| `MISSING_ARGUMENT` | 缺必填参数 | ✅ | ❌ |
| `INVALID_ARGUMENT` | 参数非法/未知工具 | ✅ | ❌ |
| `PARSE` | 返回体解析失败 | ✅ | ❌ |
| `TIMEOUT` | 执行超时 | ❌ | ❌（避免翻倍等待） |
| `NETWORK` | 连接/DNS/IO | ❌ | ✅ |
| `HTTP_4XX` | 普通 4xx | ❌ | ❌ |
| `HTTP_5XX` | 5xx | ❌ | ✅ |
| `RATE_LIMIT` | 429/限流 | ❌ | ✅ |
| `AUTH` | 401/403/鉴权 | ❌ | ❌ |
| `NOT_FOUND` | 资源不存在 | ❌ | ❌ |
| `NO_DATA` | 查询成功但无数据 | ❌ | ❌ |
| `UPSTREAM` | 数据源整体不可用 | ❌ | ✅ |
| `PERMISSION` | 权限拒绝 | ❌ | ❌ |
| `OTHER` | 认不出 | ❌ | ❌ |

- `ToolReply.error(text)` 按文案推断；`ToolReply.error(text, kind)` 显式指定；
  `ToolReply.errorKind()` 从 `meta.errorKind` 读回（旧数据缺省 `OTHER`）。
- `ToolErrorClassifier.classify(Throwable)` 异常类型优先（`IllegalArgumentException` /
  `HttpTimeoutException` / `ConnectException` / `SecurityException`），文案只兜底。
- 旧字符串工具只在明确错误前缀（`Error:`、`参数缺失`、`Unknown tool` 等）时进入
  契约计数；成功载荷里的“不可用/无数据”说明不会被误判。

## 3. 只读重试

`ToolRuntime.executeWithRetry`：

- 只对 `ToolDef.readOnly()`；
- 只对 `NETWORK / HTTP_5XX / RATE_LIMIT / UPSTREAM`；
- 总共最多 2 次（首次 + 1 次重试），间隔 250ms；
- 写工具、审批工具、legacy 字符串工具、参数/鉴权/404/超时都不重试；
- 中断即抛 `CancelledException`，不吞停止请求；
- 守卫只看到最终结果（一次调用），执行账本也只记一次（elapsed 含重试）；
- 每次重试打 `[tool-retry] <tool> kind=<kind> attempt=2/2`。

## 4. Canonical 指纹与排除工具

- `CanonicalJson`（`agent/util`）：对象键字典序、数组保序、字符串转义；
  `Map` 与 `JsonObject` 等价。`ApprovalScope` 的“总是允许”指纹也改用它，口径统一。
- `ToolRuntime` 传给 `ToolLoopGuard` 的 `input` 改为 `CanonicalJson.of(argsMap)`。
- `ToolLoopGuard.excludeTools(...)`：排除工具不进入窗口、指纹计数或证据；
  `ToolRuntime` 默认排除 `get_job_status`、`get_batch_status`、`get_backtest_job`、
  `get_latest_diagnosis`、`get_diagnosis_progress`、`factor_run_status`、`task_wait`
  （合法长轮询，最终仍受 `maxTurns` 预算约束）；名单集中登记在 ToolRuntime.POLLING_TOOLS。
- `resetRun` 只清判定状态，不清排除配置。

## 5. 观测

- `[tool-call] <tool> status=ok|failed|degraded|legacy` 保持；新增 `[tool-retry]`。
- `/api/tools/invoke` 的 `meta.errorKind` 暴露类别；`/api/tools` 已有 `readOnly/alwaysAsk`。
- 守卫 SUSPECTED/HARD 日志与 `dispatchWithVerdict` 行为不变。

## 6. 边界与风险

- 重试只针对只读工具；写工具永不自动重试，避免重复副作用。
- 工具内部已有 HTTP 重试时，工具层重试是“再补一次”而非替代；限流/5xx 下会略微增加调用。
- 超时不重试：慢源超时翻倍等待通常比失败更糟；由调用方/模型换数据源。
- legacy 分类只认强前缀，宁可漏判也不把成功载荷当失败。
- 排除长轮询工具会降低守卫对“无限轮询”的敏感度；`maxTurns` 仍是硬上限。

## 7. 测试

- `ToolErrorClassifierTest`：异常类型/文案分类、可重试与契约边界、legacy 强前缀。
- `ToolReplyTest`：`errorKind` 推断/显式/withText 保留/meta 解析。
- `ToolRuntimeTest`：
  - 只读可重试错误重试一次并成功；写工具不重试；参数错误不重试；
  - 同工具同类契约错误 3 次触发守卫第 4 层；
  - 键序不同但 canonical 相同的 4 次调用触发重复判定；
  - `get_job_status` 长轮询被排除；
  - 未知工具携带 `INVALID_ARGUMENT`。
- `CanonicalJsonTest`：键序、数组、JsonObject/Map 等价、转义。
- `ToolLoopGuardTest`：排除工具不参与任何层，其他工具仍正常触发。

## 8. 后续

- 工具可抛结构化 `ToolErrorException(kind, message)`，减少文案推断。
- 重试策略可配置（次数/退避/开关），按工具 owner 覆写。
- 工具结果脱敏（Authorization/api_key/token）与边界重试解耦，单独评估。
