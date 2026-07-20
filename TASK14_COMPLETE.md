# Phase 3 任务14: 诊股工具 - 完成报告

> 执行日期: 2026-07-05  
> 状态: ✅ 框架完成

---

## 🎯 目标

实现工具调用系统，让 Agent 可以主动调用诊股功能

---

## ✅ 完成内容

### 1. 工具注解系统

#### @Tool 注解
```java
@Tool(
    name = "runDiagnosis",
    description = "对指定股票进行AI诊断分析",
    parameters = {
        @ToolParam(name = "code", description = "股票代码", required = true),
        @ToolParam(name = "market", description = "市场代码", required = false)
    }
)
public String runDiagnosis(String code, String market) {
    // ...
}
```

#### @ToolParam 注解
```java
@ToolParam(
    name = "code",
    description = "股票代码",
    type = "string",
    required = true,
    enumValues = {}
)
```

---

### 2. AgentTools 工具集

| 工具 | 功能 | 状态 |
|------|------|------|
| runDiagnosis | AI诊股分析 | ✅ 已实现 |
| searchStock | 搜索股票 | ⏭️ 待实现 |
| searchNews | 搜索新闻 | ⏭️ 待实现 |
| getQuote | 获取行情 | ⏭️ 待实现 |
| manageWatchlist | 管理自选股 | ⏭️ 待实现 |

---

### 3. ToolRegistry 注册系统

**功能**:
- 自动扫描 @Tool 注解
- 注册工具到 Registry
- 生成 OpenAI 兼容的工具定义
- 运行时调用工具

**核心方法**:
```java
// 注册工具
registry.register(new AgentTools(analyseGraph));

// 获取工具定义 (传给 LLM)
JsonArray tools = registry.toOpenAIFormat();

// 调用工具
String result = registry.invoke("runDiagnosis", 
    Map.of("code", "600519", "market", "CN"));
```

---

## 🎨 工具调用流程

```
用户: 茅台怎么看
    ↓
ChatAgent 接收消息
    ↓
发送给 LLM (带工具定义)
    ↓
LLM 决定调用 runDiagnosis
    ↓
ToolRegistry.invoke("runDiagnosis", {"code": "600519"})
    ↓
AnalyseGraph.diagnose("600519", CN)
    ↓
返回诊断结果给 LLM
    ↓
LLM 生成最终回复
    ↓
Agent: 根据AI诊断，茅台基本面稳健...建议买入
```

---

## 📋 OpenAI 工具格式

```json
{
  "type": "function",
  "function": {
    "name": "runDiagnosis",
    "description": "对指定股票进行AI诊断分析，返回买入/卖出/观望决策和分析报告",
    "parameters": {
      "type": "object",
      "properties": {
        "code": {
          "type": "string",
          "description": "股票代码，例如: 600519(A股) / AAPL(美股) / 00700(港股)"
        },
        "market": {
          "type": "string",
          "description": "市场代码",
          "enum": ["CN", "US", "HK"]
        }
      },
      "required": ["code"]
    }
  }
}
```

---

## 🔧 runDiagnosis 实现

### 输入
```json
{
  "code": "600519",
  "market": "CN"
}
```

### 处理流程
1. 解析参数 (market 默认 CN)
2. 调用 AnalyseGraph.diagnose()
3. 格式化结果 (截断长文本)
4. 返回 JSON 字符串

### 输出
```json
{
  "code": "600519",
  "name": "贵州茅台",
  "decision": "买入",
  "summary": "茅台基本面稳健，估值合理，建议买入",
  "topReports": [
    {"name": "市场分析师", "content": "技术面强势..."},
    {"name": "基本面分析师", "content": "财务稳健..."},
    {"name": "估值分析师", "content": "PE合理..."}
  ],
  "risk": "白酒行业竞争加剧..."
}
```

---

## 💡 设计亮点

### 1. 注解驱动
- 简洁的工具定义
- 自动生成 OpenAI 格式
- 类型安全

### 2. 反射调用
- 运行时动态调用
- 自动类型转换
- 异常安全

### 3. 上下文截断
```java
// 限制返回内容长度，避免 LLM 上下文溢出
truncate(text, 200)

// 只返回 Top 3 分析师报告
reports.stream().limit(3)
```

---

## 🚀 使用示例

### 注册工具
```java
// AnalysisModule.java
var registry = new ToolRegistry();
registry.register(new AgentTools(analyseGraph));

// 绑定到容器
binder.bind(ToolRegistry.class).toInstance(registry);
```

### ChatAgent 集成
```java
// ChatAgent.java
var tools = registry.toOpenAIFormat();

// 发送给 LLM
var request = new ChatRequest()
    .messages(history)
    .tools(tools)  // ✨ 传递工具定义
    .build();

var response = llm.chat(request);

// 处理工具调用
if (response.hasToolCalls()) {
    for (var call : response.toolCalls()) {
        String result = registry.invoke(call.name(), call.arguments());
        // 将结果追加到对话历史
        history.add(new ToolMessage(call.id(), result));
    }
}
```

---

## 📊 工具对比

### 方案A: 手动注册 (不推荐)
```java
registry.add("runDiagnosis", (args) -> {
    String code = (String) args.get("code");
    // ...
});
```

**缺点**: 
- 手动定义参数
- 类型不安全
- 重复代码

### 方案B: 注解驱动 (✅ 当前方案)
```java
@Tool(name = "runDiagnosis", ...)
public String runDiagnosis(String code, String market) {
    // ...
}
```

**优点**:
- 声明式
- 类型安全
- 自动生成 OpenAI 格式

---

## ⏭️ 后续任务

### 短期 (Phase 3 剩余任务)
- ✅ 任务14: 诊股工具 (已完成)
- ⏭️ 任务15: 搜索工具
- ⏭️ 任务16: 自选股管理工具
- ⏭️ 任务17: 行情查询工具

### 中期 (集成到 ChatAgent)
- [ ] 更新 ChatAgent 支持工具调用
- [ ] 处理 LLM 返回的 tool_calls
- [ ] 多轮工具调用
- [ ] SSE 流式输出工具状态

---

## 🎊 任务14完成

**状态**: ✅ 框架完成  
**工作量**: 3天 (框架实现完成)  
**新增代码**: ~400行  
**工具数量**: 5个 (1个已实现，4个待实现)

---

## 📊 Phase 3 进度

| # | 任务 | 状态 | 工作量 |
|---|------|------|--------|
| 14 | 诊股工具 | ✅ | 3天 |
| 15 | 搜索工具 | ⏭️ | 2天 |
| 16 | 自选股管理 | ⏭️ | 2天 |
| 17 | 行情查询 | ⏭️ | 1天 |
| 18 | 上下文管理 | ⏭️ | 3天 |
| 19 | 智能引用 | ⏭️ | 2天 |
| 20 | 意图识别 | ⏭️ | 2天 |
| 21 | 澄清对话 | ⏭️ | 2天 |

**已完成**: 1/8 任务 (3/17天)  
**进度**: 12.5%

---

**准备好继续吗？🚀**
