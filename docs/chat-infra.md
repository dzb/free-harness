# Chat Infra 接缝

> 总路线（Track/Slice）见 [infra-refactor-roadmap.md](infra-refactor-roadmap.md)。

> 状态：Phase 1 起步。目标是把 chat 运行时从 `ChatAgent` 大对象里逐步抽出，不做一次性重写。
> WebUI 暂不维护，后续重做时直接接 SAEP。

## 已完成

### EventSink

```text
ChatAgent / 未来的 Goal / Loop / Subagent
        ↓
ChatEventSink（app/chat/event）
        ↓
SseChatEventSink（当前）
TUI 直接消费 SAEP（当前）
ACP（后续）
```

- `ChatEvent`：唯一信封
- `ChatEvents`：事件名与 payload 的唯一映射点
- `ChatBlockEmitter`：`ChatAgent.ChatListener` → `ChatEventSink` 的唯一装配点
- 初始 chat 流与 HITL 续流共用 `ChatBlockEmitter`
- 不再输出旧 `status/index/text` 字段

### ChatSessionRepository

```text
ChatAgent → ChatSessionRepository ← ChatSessionStore
                                  ← 未来 SQLite/远程实现
```

- `ChatSessionRepository` 只暴露 ChatAgent 需要的会话读写面
- `ChatSessionStore` 是当前实现，SQLite/文件细节仍留在 store
- `ChatModule` 把接口绑定到同一个 `ChatSessionStore` 实例
- 后续可把 `AddResult/TruncateResult/SessionInfo` 平移到接口，减少对 store 类型依赖

## 下一刀

- `ChatRunCoordinator`：准入、队列、steer、停止（已抽出）
- `ChatApprovalService` / `ChatJournalService`：HITL 状态与 journal 生命周期（已抽出）
- `ChatResumeCoordinator`：审批续跑入口（已抽出；AgentRunner 续跑仍由 ChatAgent 回调）
- `ChatHandlers`：已按路由组拆成 10 个 handler 类（B4）
- `ProgramScheduler`：已接入 Loop（`claimDue` + `LoopService`），Goal/子代理复用待后续
- `TransportAdapter`：SSE / TUI / ACP

## 约束

- `ChatAgent` 对外 API 暂时保持，内部逐步委托
- 每抽一层先补 characterization test，再删旧路径
- 不做一次性大重构；按 SAEP → Loop → Goal → Subagent 的纵向切片推进
