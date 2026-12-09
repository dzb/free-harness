# 多轮历史回放（ChatHistoryPolicy）

> Infra：吸收 solon-ai `HistoryMode` 的「越近越全」分层，替换此前所有轮次
> 按同一预算回放工具摘要的做法。只改变 **进 LLM 的历史文本**，不改变会话落盘格式。

## 1. 问题

旧 `ChatAgent.chatHistory`：

- 所有轮次都按同一 `ChatReplayPolicy` 渲染工具摘要，最近细节不够、旧轮次又占预算；
- 工具结果全文已经在 `ChatBlockStore` sidecar 里，但从不回放；
- 历史总量 8K 字符一刀切，近期关键工具结果可能被更早的摘要挤掉。

## 2. 分层

`ChatHistoryPolicy` 按距当前轮的轮数分三档：

| 距离 | 档位 | 内容 |
|---|---|---|
| 最近 `fullRounds` 轮 | `FULL` | 正文 + 工具调用 + 工具结果**全文**（sidecar 可用时按块裁剪；缺失回落摘要） |
| 再往前 `digestRounds` 轮 | `DIGEST` | 正文 + 工具调用 + 结果摘要 |
| 更早 | `FINAL` | 只留正文与附件名（工具调用/结果不回放） |

默认：

```java
new ChatHistoryPolicy(6, 2, 2, 1500, 3000, 2000, 1500, 8000)
// maxRounds=6, fullRounds=2, digestRounds=2, userChars=1500,
// FULL 轮 3000 字符, DIGEST 轮 2000, FINAL 轮 1500, 总预算 8000
```

- 轮次从最近向更早遍历，**近期优先**占预算；
- 总预算是硬上限：渲染器追加省略号后，`ChatHistoryBuilder` 会按剩余预算再裁一次；
- 只回放「user + 有回答的 assistant」成对轮次；失败/空回答轮不进上下文；
- 同一 user 后可能有多条 assistant（审批卡 + 续跑后的最终回答）：从后往前取
  **最后一条有内容的 assistant**，审批卡不会冒充回答；
- 当前 user 及其后的消息不进历史（本轮由调用方单独传）。

## 3. FULL 的全文

`ChatMessage.ToolResult.detailRef` 指向 `sessions/blocks/{sessionId}/{ref}`：

- `detailRef` 存在且 sidecar 可读 → `render` 用全文（按 `textBudgetChars` 裁剪）；
- 缺失/越权/未启用 → 回落 `ToolResult.summary`；
- 单轮预算（默认 3K）与总预算（8K）共同限制膨胀；
- 工具过程仍折在 **assistant content 文本**里，不重建真实 `tool_calls`/`tool` 消息——
  避免历史回放制造悬空 call id，保持现有 OpenAI 兼容消息形状。

## 4. 观测/调整

- `ChatReplayPolicy.Detail` 三档；旧 `render(blocks,budget)` 仍是 `DIGEST` 兼容入口。
- `ChatHistoryPolicy` 是 app 内部 record；默认值在 `ChatAgent` 初始化，暂未暴露
  `chat.history.*` 配置（避免为单一场景增加配置面）。需要调参时改
  `ChatAgent.historyPolicy` 或构造新 policy（测试/嵌入方）。
- 历史体积仍是**字符估算**，不是 token 精确计量；最终由 LLM 上下文上限兜底。

## 5. 边界

- 不是完整 tool-call 回放：模型看到的是“工具过程文本”，不能依赖历史中的工具
  call id 继续调用；需要真实执行时重新调用工具。
- 旧轮次降为 FINAL 会丢工具细节；这是预算换来的，最近轮次优先。
- sidecar 被清理/丢失时 FULL 自动降级摘要，不会伪造全文。
- 思考块仍默认不回放（`includeThinking=false`）。
- 历史总预算与 `AgentRunner` 单轮压缩预算是两套机制：前者管多轮 chat，后者管
  单次长循环的上下文压缩。

## 6. 测试

- `ChatBlockModelTest`：FINAL 只回放正文/附件；FULL 使用 detail loader 并回落摘要；
  分层边界与单轮预算。
- `ChatHistoryBuilderTest`：最近 FULL、之后 DIGEST、更早 FINAL；sidecar 缺失回落；
  总预算严格不超且近期优先；空/无回答轮跳过；审批卡后仍选中最终回答。

## 运行中插话

插话（`docs/chat-steer.md`）只进当前 run 的邮箱，**不写入** `ChatSessionStore`；
因此历史回放不会包含插话文本，刷新后也不会出现。它影响的是当前 run 后续轮次的上下文。
