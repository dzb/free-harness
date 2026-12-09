# 前端 Agent 化设计：从仪表盘到 Agent Rich Client

> 状态：**已实施**（U1/F1/F2/F3 全部完成）。膨胀周期第三条线。
>
> 落地注（U1 + 组件升级）：① 用户补充需求"按钮和 tools 挂上"采纳为**动作域统一**——
> `POST /api/tools/invoke`（用户点击=授权 preAllow，DENY 规则仍先查；parsedJson 双通道
> 返回）；渲染域保留 REST（"看"不是"做"）；② 首个试点：AppHeader 采集按钮 →
> ensure_data 工具投影 + data_status 就绪徽标；③ naive-ui 2.45.3 的 Flex.mjs 与
> vite 8 rolldown 有 PARSE_ERROR 回归（bisect 定位），钉 2.45.2。定位：TUI 已是 agent-first 参照规格；
> 前端 agent 化**不是重写**，是把"传统仪表盘"改造成"agent 的 rich client"——
> 判据：用户表达意图的方式从"找按钮"变成"说话"，按钮退化为高级模式。

## 0. 现状与地基

**后端协议基础已齐**（本周期自主能力线的副产品）：
- `ChatResponse` = sealed 接口八形态（Text / Diagnosis(含结果) /
  **DiagnosisStreaming(含 SSE url)** / **Approval(含 toolCallId/toolName/参数)** /
  ProfileGuidance / Error）——类型判别渲染的地基
- HITL 回传：`POST /api/chat/hitl/respond`；`?stream=1` 返回 SSE（审批 v2 的逐卡决策不变，
  Web/TUI 复用普通 chat 的增量渲染）
- 观测面四件：`/api/tools`（能力池分组）、`/api/heartbeat/status`、
  `/api/scheduler/{status,trigger}`、`/api/memory/stats`
- 事件流：`/api/events/stream`（SSE）

**前端现状**：ChatView(480L) 已会 EventSource 渲染诊断流；6 视图 + 5 Pinia store；
naive-ui + lightweight-charts。

**缺口**：① ChatResponse 无工具轨迹变体（agent 用了什么工具前端不可见）；
② ApprovalResponse 无交互卡片（web 端 HITL 断裂——agent 请批后用户只能看文字）；
③ agent 自主性（心跳/记忆/标定提案）在 web 上不可见。

## 1. F1——会话层升级（核心）

### 1.1 后端配套：ChatResponse 加 ToolTrace 变体

```java
record ToolTraceResponse(String text, String sessionId,
                         List<ToolUse> tools) implements ChatResponse {}
record ToolUse(String tool, String argsSummary, String resultSummary, long elapsedMs) {}
```
- ChatAgent 组装 response 时附带（AgentRunner.toolsUsed 已有 per-tool 名单，
  补 per-tool 摘要——ToolRuntime dispatch 处收集）
- web 渲染折叠式时间线（学 TUI 的工具事件渲染）

> 落地注（F1 完成）：① ToolTrace = `AgentRunner.ToolUse`（tool/argsSummary/
> resultSummary/elapsedMs）随 RunReport 与 Suspended 携带（resume 透传不丢前段轨迹）；
> ② `ChatResponse.ToolTraceResponse` 取代 TextResponse（有轨迹时）；③ 审批卡 respond
> 端点返回的就是恢复后续跑结果——前端 applyChatResponse 直接消费（二次挂起/轨迹/
> 诊断流各形态通吃）；④ ChatMsg.resolved 标记防审批卡重复提交。

### 1.2 前端：审批卡 + 工具轨迹卡 + 诊断流通用化

- **审批卡**：ApprovalResponse → naive-ui 卡片（工具名/参数/批准·拒绝按钮）
  → `POST /api/chat/hitl/respond?stream=1` → 恢复轮增量渲染；审批 v2 的卡片/队列
  逻辑仍在服务端，前端只消费流。**打通 web 端 HITL**
- **工具轨迹卡**：ToolTraceResponse → 折叠时间线组件（NToolTrace）
- **诊断流**：现有 EventSource 逻辑抽成通用"agent 卡片"渲染（N DIAGNOSIS 卡），
  从特例升级为通道

## 2. F2——Agent 状态面（新视图）

新增 "Agent" 视图（四面板，全部消费既有观测面 API）：
- **能力池**：/api/tools 按 ability 分组（11 组 + whenToUse）
- **心跳**：/api/heartbeat/status（节拍窗口/最近报告/in-flight）
- **任务表**：/api/scheduler/status + 手动 trigger
- **记忆**：/api/memory/stats（类型存量/hits 榜）+ /api/memory 列表浏览
- **标定提案**：calibration_proposals（proposed 列表 + approve/reject）——
  C3"人审批"的 web 落地（提案路由已落地：GET /api/calibration/proposals + POST .../{id}/decide）

## 3. F3——传统视图的 agent 入口

- 每视图加"问 agent"上下文入口（当前视图状态预填 chat 上下文）
- 表单结果与 chat 卡片复用同组件（BacktestNavChart 等直接给 chat 用）

## 4. 明确不做

- 通用 generative UI 框架（LLM 生成组件——过度工程；naive-ui 卡片 + 类型判别够用）
- 6 个传统视图重写（F3 只加入口）
- 新状态库/新框架（Pinia + naive-ui 够用）
- 浏览器端第二个 agent（前端永远经后端 agent——单一守卫与安全边界）

## 5. 验收

- F1：web 端发起对话 → agent 调工具 → 工具轨迹卡渲染 → 需审批时出审批卡 →
  批准后对话恢复（全链路不碰 TUI）
- F2：Agent 视图四面板 + 标定提案审批闭环
- F3：任一传统视图一键把上下文带进对话
