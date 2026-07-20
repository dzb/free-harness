# freeway-agent 对话型重新设计

## 现状 vs 目标

```
现状:  HTTP API → 单次诊股 → JSON 报告 → 结束
         /api/analysis/{code}/stream → SSE → 前端展示 → 完了

目标:  WebSocket/SSE 对话 → 多轮交互 → 工具调度 → 持续上下文
        用户: "茅台怎么看？"
        Agent: "正在分析..." → [搜索+诊股] → "技术面偏空，但基本面..."
        用户: "那五粮液呢？对比一下"  
        Agent: [多轮上下文感知] → 对比分析
        用户: "把茅台加入自选，每天下午4点自动诊股"
        Agent: ✓ 已添加，已设置定时任务
```

## 核心架构：Router + Tool Graph

```
用户消息 → IntentRouter(LLM) 
  ├─ tool_calls: [run_diagnosis("600519", "full", "value")]
  │    └─ DiagnoseGraph (现有 DAG) → 结果注入对话
  ├─ tool_calls: [search_news("茅台 最新消息")]
  │    └─ SearchRouter (现有) → 结果注入对话  
  ├─ tool_calls: [manage_watchlist("add", "600519", "CN")]
  │    └─ WatchlistStore (现有) → 结果注入对话
  └─ no tool: 直接 LLM 回复 (基于历史上下文)
```

## 为什么用 Tool-based 而不是 DAG 编排？

DAG 适合固定流程（诊股：collect→7analyst→debate→pm），但对话是**开放式的**——用户可能问任何事情。用 LLM 做路由 + 工具是最好的：

1. **LLM 理解意图**——"茅台最近出什么事了" vs "茅台值得买吗" vs "茅台对比五粮液"——三个不同意图
2. **工具是现有能力**——诊股、搜索、回测、自选管理都是现成的
3. **多轮上下文**——对话历史让 LLM 知道"上次提到的那个股票"
4. **可扩展**——加新工具只需注册，不动核心流程

## 工具定义

```java
// 所有现有能力封装为 Tool
Tool runDiagnosis     = "诊股: {code} {mode?} {philosophy?}"
Tool runBacktest      = "回测: {code} {from?} {to?}"  
Tool searchStock      = "搜索股票: {query}"
Tool getQuote         = "实时行情: {code}"
Tool getKLine         = "K线: {code} {days?}"
Tool searchNews       = "新闻搜索: {query}"
Tool manageWatchlist  = "自选管理: {action:add|remove|list} {code?} {market?}"
Tool checkPortfolio   = "查看组合"
Tool runBatchDiagnosis= "批量诊股: {market}"
Tool compareStocks    = "对比: {codes...}"
```

## 对话引擎：ChatAgent

```java
public class ChatAgent {
    // 单入口，SSE 流式输出
    void handle(String sessionId, String userMessage, SseEmitter emitter) {
        List<Message> history = memory.load(sessionId);
        history.add(userMessage);
        
        // 多轮 Tool Calling (类似 Manager 的 chatWithTools，但现在路由是开放的)
        for (int turn = 0; turn < MAX_TURNS; turn++) {
            Response r = deepLlm.chatWithTools(SYSTEM_PROMPT, history, ALL_TOOLS, executor);
            if (r.isText()) {
                emitter.send(r.text());  // 流式回复
                memory.save(sessionId, history);
                return;
            }
            if (r.hasToolCalls()) {
                for (var tc : r.toolCalls()) {
                    emitter.send("tool:" + tc.name + " running...");
                    String result = executeTool(tc);
                    history.add(toolResult(tc, result));
                    emitter.send("tool:" + tc.name + " done");
                }
            }
        }
    }
}
```

## SSE 协议扩展

当前 SSE 只推送进度。对话需要更丰富的消息类型：

```
event: progress    → {"node":"market","status":"done","progress":22}
event: chat        → {"role":"assistant","content":"茅台今天..."}  // 文本回复
event: tool_start  → {"tool":"diagnosis","args":"600519"}          // 工具开始
event: tool_result → {"tool":"diagnosis","result":{...}}           // 工具结果
event: error       → {"message":"..."}
```

前端根据 event type 渲染不同 UI：进度条、文本气泡、工具调用卡片、Markdown 报告。

## 前端改造

```
┌─────────────────────────────────────────────┐
│  Freeway Agent (对话模式)                      │
├─────────────────────────────────────────────┤
│  ┌─────────────────────────────────────────┐ │
│  │ 聊天区                                    │ │
│  │  User: 茅台怎么看？                         │ │
│  │  Agent: [正在搜索...]                       │ │
│  │  Agent: [技术分析中 ████░░ 45%]            │ │
│  │  Agent: 当前茅台PE=17.66，低于历史中枢...    │ │ ← Markdown
│  │  User: 对比五粮液                          │ │
│  │  Agent: [对比诊股中...]                     │ │
│  │  Agent: 茅台 vs 五粮液对比报告...            │ │
│  └─────────────────────────────────────────┘ │
│  ┌─────────────────────────────────────────┐ │
│  │ [输入框]                           [发送] │ │
│  └─────────────────────────────────────────┘ │
└─────────────────────────────────────────────┘
```

左边保留现有的行情表+K线图，右侧从固定报告变成对话窗口。用户可以在对话区和现有图表间切换。

## 实现路径

### Phase 1: Tool Registry + Chat Agent 核心
- ChatAgent 类：对话循环 + 工具执行 + SSE 流式
- Tool 注册：包装现有的 7 个分析师、SearchRouter、WatchlistStore 等
- `/api/chat` 端点：接受 SSE 连接，每轮对话返回流式结果
- 多轮记忆：`ChatMemory`（类似 DiagnosisMemory，按 session 存储对话历史）

### Phase 2: 前端对话 UI
- 聊天组件：气泡、Markdown 渲染、内嵌进度条
- 诊股报告在对话中内嵌展示（复用现有 NCollapse）
- 输入框支持快捷指令（/诊股 /自选 /回测）

### Phase 3: 工具增强 + 定时任务 + 推送
- 回测对话："过去3个月600519表现如何"→自动触发回测
- 定时诊股 + 主动推送（已有 auto.diag，增加结果推送）
- 情绪分析对话："市场现在什么情绪？"

### Phase 4: 多模态（可选）
- K线图分析（截图→视觉理解）
- 语音输入

## 与 freeway-flow v2 的关系

当前 DAG 不改——诊股、回测这些固定流程仍然用 freeway-flow 图。对话层面用 LLM 路由 + 工具调用。

v2 的改进（TaskComponent 直接绑定、link(from,to) 显式）在诊股图重构时用得上，但不是这次对话改造的硬依赖。

## 需要新增的核心文件

```
freeway-agent-backend/src/main/java/com/jujin/agent/
├── chat/
│   ├── ChatAgent.java          // 对话引擎
│   ├── ChatMemory.java         // 对话记忆（session → history）
│   ├── ChatTool.java           // 工具定义（record: name, description, schema）
│   ├── ToolRegistry.java       // 工具注册表
│   └── handler/
│       └── ChatHandler.java    // /api/chat SSE 端点
├── analysis/                   // 现有代码，基本不改
freeway-agent-web/src/
├── components/
│   ├── ChatView.vue            // 对话界面
│   └── ChatBubble.vue          // 聊天气泡
```

## 为什么这个设计可行

1. **LLM 路由比硬编码规则灵活**—"茅台出什么事了"和"600519 news"都到搜索
2. **工具封装现有能力**—不改 7 个分析师，不碰 DAG
3. **SSE 已经工作**—只需扩展 event types
4. **freeway-flow v2 在未来**—等诊股图重构时切换，对话层不受影响
5. **风险可控**—Phase 1 改动最小（一个 ChatAgent + 一个端点），后续迭代

## 关键设计权衡

| 决策 | 选择 | 理由 |
|------|------|------|
| 路由方式 | LLM tool calling | 自然语言→意图，比正则匹配灵活 |
| 流式输出 | SSE (已有) | WebSocket 更重，当前够用 |
| 记忆存储 | 文件 JSON (类似 DiagnosisMemory) | 无需新依赖 |
| 前后端通信 | SSE + 自定义 event types | 进度、文本、工具结果统一协议 |
| 现有 API 兼容 | 完全兼容 | `/api/analysis/{code}` 保留不动 |
