# ACP v1 只读 stdio 宿主（D1a/D1b）

`java -jar free-harness.jar acp`（或 `dist/bin/free-acp.sh`）启动一个 **JSON-RPC 2.0
newline-delimited** 的 ACP 宿主：stdin 读请求，stdout 只写协议，日志/容器输出全部 stderr。

启动顺序：`AgentApp.main` 首参 `acp` → `AcpMain.run` 先保存原始 stdout 作为协议流、
`System.setOut(System.err)`，再以 `AgentApp.start(args, http=false)` 启动容器
（不装 `HttpModule`，不写端口文件）。stdin EOF 后 `finally` 关闭容器。

## 方法（v1，只读）

| 方法 | 说明 |
|---|---|
| `initialize` | 返回 `protocolVersion=1`；promptCapabilities image/audio/embeddedContext=false；sessionCapabilities close={}；mcp=false；authMethods=[]；agentInfo=free-harness |
| `session/new` | `cwd` 必须是存在的绝对目录；返回 `acp-<uuid>`；会话以 READONLY 审批模式创建 |
| `session/prompt` | 只接受 text block；同会话并发 → `-32000`；虚拟线程执行并流式 `session/update` |
| `session/cancel`（notification） | `ChatAgent.stop`；对应 prompt 以 `stopReason=cancelled` 返回 |
| `session/close` | 停止、解除映射；不删会话历史 |

不支持（且不广告）：load/resume/list/permission/MCP/configOptions → `-32601`；非 text prompt block → `-32001`。

## 流式事件

- `agent_message_chunk`：`{sessionUpdate, content:{type:"text",text}}`；**有 delta 时不再补发最终文本**，
  无 delta 时补发一次完整回答。
- `tool_call`：`toolCallId` 自生成、`kind=other`、`status=completed|failed`、`rawInput/rawOutput` 为摘要。
- prompt 响应：`{stopReason:"end_turn"|"cancelled"|"refusal"}`。

## 错误码

| 码 | 含义 |
|---|---|
| `-32700` | 非法 JSON |
| `-32601` | 未知/不支持方法 |
| `-32600` | 缺 method 的 request |
| `-32603` | 内部错误 |
| `-32602` | 参数非法（cwd/空 prompt/其他） |
| `-32003` | 未 initialize 前调用其他方法 |
| `-32002` | 未知会话 |
| `-32001` | 不支持的 prompt block（非 text） |
| `-32000` | 同会话并发 prompt |

## 桥接

`AcpAgentPort` 是测试接缝；`ChatAgentAcpBridge` 生产实现：

- `newSession` → `ChatAgent.createSession(local, default)` + `setApprovalMode(READONLY)`；
  写工具被权限层直接拒绝，不接 HITL。
- `prompt` → `ChatAgent.chat(local, text, listener, chatSid, null, default)`；
  `onDelta`/`onToolUse` 转 `session/update`。
- `cancel` → `ChatAgent.stop`；`close` → stop + 解除映射（不 clearSession）。
- `cwd` 只校验并保存，不绑定工具工作目录。

## 边界

- 只读：不接审批/写操作/图片/音频/MCP；出现 ApprovalResponse 视为不支持。
- 不跨进程持久化 ACP 会话；`session/close` 后 id 失效。
- 不新增模型工具；实际工具面以运行时 `/api/tools` 为准（ACP 与 chat 共用同一 ToolFace）。
