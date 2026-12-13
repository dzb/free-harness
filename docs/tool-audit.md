# 工具审计 JSONL（D2c-2）

D2c-1 的内存审计 seam 落盘为会话无关的 JSONL，并提供只读查询 API。

## 存储

- 默认 `DataLayout.auditDir()/tools.jsonl`（用户级 `audit/`）；测试可指定路径。
- 每事件一行 JSON，**只白名单字段**：
  `ts/auditId/session/tool/argsFingerprint/resourceClass/sideEffect/status/errorKind/
  elapsedMs/outputChars/degraded/legacy/reason`；绝不记录参数或结果原文。
- `synchronized` 追加（CREATE+APPEND）；父目录自动创建；POSIX 0600；
  写失败 WARN + fail-open（不影响工具执行）。

## 轮转

| 配置（系统属性） | 默认 | 说明 |
|---|---|---|
| `audit.tool.maxBytes` | 20971520（20MB） | active 超过即轮转 |
| `audit.tool.keepFiles` | 2 | 保留 `tools.1.jsonl`…`tools.N.jsonl` |

轮转：删除最旧 → 依次后移 → active → `tools.1.jsonl`。查询合并 active + 全部轮转文件，
按 `ts` 新→旧；坏行跳过。

## 查询

`ToolAuditFilter(sessionId, tool, status, since, until, limit)`：

- `sessionId/tool/status`：空 = 不限；status 大小写不敏感（DENIED/OK/…）
- `since/until`：毫秒（API 也接受 ISO-8601）
- `limit`：默认 50，最大 200

## API

`GET /api/audit/tools?sessionId=&tool=&status=&since=&until=&limit=`

- 严格鉴权（`AdminAuth.requireStrict`：loopback 或 Bearer token）
- 响应 `{count, items}`；不暴露文件路径或参数/结果原文
- `limit` 非整数 → 400

## 接线

`OpsModule` 绑定 `ToolAudit`，RuntimeHook.start 中
`ToolRuntime.setAuditSink(ToolAudit)`（ToolRuntime 不可用时 WARN，不阻断启动）；
路由 `/api/audit/tools`。工具面保持 81，ChatModule 不改。

## 边界

- 审计是旁路：sink 异常、磁盘满、轮转失败都不改变工具执行/审批/返回值。
- 文件是用户级数据，不随会话删除清理；不进入系统提示或模型上下文。
