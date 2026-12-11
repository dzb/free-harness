# 消息搜索

对话页支持跨会话搜索当前账户的历史消息，含工具调用/结果摘要与附件名。
入口：对话页右上 `🔍`，或快捷键 `⌘/Ctrl Shift F`。

## 行为

- 范围：当前 `userId + accountId` 的所有会话（每会话最多现有 100 条滚动窗口）；
- 匹配：大小写不敏感子串，覆盖消息正文、`ToolUse` 名称/参数摘要、
  `ToolResult` 摘要、附件名；思考块不参与搜索；
- 返回：`sessionId / sessionTitle / role / messageIndex / timestamp / snippet`，
  按消息时间倒序，最多 30 条（接口上限 50）；
- 点击结果：切换到对应会话，按时间戳定位消息并高亮 2.5 秒；
- 空查询 400；无命中显示“无命中”。

## API

```http
GET /api/chat/search?q=茅台&userId=local&accountId=default&limit=30
```

```json
{
  "query": "茅台",
  "count": 1,
  "hits": [{
    "sessionId": "sess_x",
    "sessionTitle": "估值研究",
    "role": "assistant",
    "messageIndex": 1,
    "timestamp": "2026-12-01T10:01:00",
    "snippet": "茅台估值结论：中性"
  }]
}
```

- `userId/accountId` 走安全 ID 校验；只查该用户该账户的会话；
- 不经过 LLM，不需要 LLM 就绪；
- 不返回完整消息/工具结果全文，只返回上下文 snippet。

## 实现

- `ChatSessionStore.search`：遍历 `getUserSessions`，`getMessages` 懒加载磁盘会话，
  线性扫描并构造 snippet；
- `ChatHistoryHandlers.SearchMessages`：参数校验 + JSON 映射；`ChatModule` 注册路由；
- `ChatPanel`：🔍 按钮 / 全局事件 `fh-message-search`；`ShortcutHost` 拦截
  `⌘/Ctrl Shift F` 后派发；
- 结果点击复用 `onSessionSwitch`，时间戳定位，避免 index 因空消息过滤漂移。

## 边界

- **线性扫描，不是 FTS**：会话/消息规模小（100 条/会话）时足够；大量会话可后续接
  SQLite FTS/embedding；
- 不搜跨用户/跨账户；不搜 TUI/诊断账本/研究报告（分别走各自历史/搜索）；
- 搜索结果是快照，不实时跟随当前会话新增；
- 关键词长度为 1 也允许，但极短词可能命中较多；上限 30 条。

## 测试

- `ChatSessionStoreTest.searchMessagesAcrossSessionsWithOwnerAndAccountScope`：
  多会话命中、工具摘要命中、时间倒序、用户/账户隔离、空查询；
- `ChatPanel.spec.ts`：🔍 打开、输入/搜索、调用 `/api/chat/search`；
- `ShortcutHost.spec.ts`：`⌘/Ctrl Shift F` 派发 `fh-message-search`。
