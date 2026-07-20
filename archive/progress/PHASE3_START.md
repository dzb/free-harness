# Phase 3: 对话式 Agent 增强 - 启动

> 开始日期: 2026-07-05  
> 前置: Phase 1 + Phase 2 已完成 ✅

---

## 🎯 Phase 3 目标

增强对话式交互能力，实现真正的 AI Agent

---

## 📋 Phase 3 任务清单

基于 FOUNDATION_PLAN.md，Phase 3 的核心任务：

### 3.1 工具调用能力 (2-3周)

#### 任务14: 诊股工具 (3天)
**目标**: Agent 可以主动调用诊股功能

**实施方案**:
```java
@Tool(name = "runDiagnosis", description = "对股票进行AI诊断分析")
public String runDiagnosis(
    @Param("code") String code,
    @Param("market") String market
) {
    var result = analyseGraph.diagnose(code, Market.valueOf(market));
    return formatDiagnosisResult(result);
}
```

**用户交互**:
```
用户: 茅台怎么看
Agent: [调用 runDiagnosis("600519", "CN")]
Agent: 根据AI诊断，茅台当前基本面稳健...建议买入
```

---

#### 任务15: 搜索工具 (2天)
**目标**: Agent 可以搜索新闻和股票

**实施方案**:
```java
@Tool(name = "searchNews")
public String searchNews(
    @Param("query") String query,
    @Param("limit") int limit
) {
    var results = newsAdapter.search(query, limit);
    return formatNewsResults(results);
}

@Tool(name = "searchStock")
public String searchStock(@Param("keyword") String keyword) {
    var results = stockSearchService.search(keyword);
    return formatStockResults(results);
}
```

---

#### 任务16: 自选股管理工具 (2天)
**目标**: Agent 可以管理自选股

**实施方案**:
```java
@Tool(name = "manageWatchlist")
public String manageWatchlist(
    @Param("action") String action,  // add/remove/list
    @Param("code") String code
) {
    return switch (action) {
        case "add" -> addToWatchlist(code);
        case "remove" -> removeFromWatchlist(code);
        case "list" -> listWatchlist();
        default -> "Unknown action";
    };
}
```

---

#### 任务17: 行情查询工具 (1天)
**目标**: Agent 可以查询实时行情

**实施方案**:
```java
@Tool(name = "getQuote")
public String getQuote(
    @Param("code") String code,
    @Param("market") String market
) {
    var quote = quoteService.getQuote(code, Market.valueOf(market));
    return formatQuote(quote);
}
```

---

### 3.2 上下文记忆 (1-2周)

#### 任务18: 会话上下文管理 (3天)
**目标**: 保持多轮对话上下文

**实施方案**:
```java
public class ConversationContext {
    private String sessionId;
    private List<Message> history;
    private Map<String, Object> state;  // 当前关注的股票、市场等
    
    public void updateState(String key, Object value) {
        state.put(key, value);
    }
    
    public Object getState(String key) {
        return state.get(key);
    }
}
```

**示例对话**:
```
用户: 茅台怎么看
Agent: [设置 state.currentStock = "600519"]
      茅台基本面稳健...

用户: 它的PE是多少  
Agent: [读取 state.currentStock]
      [调用 getFundamentals("600519")]
      茅台的PE是35.6倍
```

---

#### 任务19: 智能引用 (2天)
**目标**: Agent 可以引用之前的对话

**实施方案**:
```java
// 提取对话中的实体
EntityExtractor.extract(userMessage);
// 结果: {stocks: ["600519"], topics: ["PE"], actions: ["查询"]}

// 解析代词引用
PronounResolver.resolve("它", context);
// "它" → context.state.currentStock → "600519"
```

---

### 3.3 多轮对话优化 (1周)

#### 任务20: 意图识别 (2天)
**目标**: 准确理解用户意图

**实施方案**:
```java
public enum Intent {
    DIAGNOSIS,      // 诊股
    SEARCH_NEWS,    // 搜索新闻
    SEARCH_STOCK,   // 搜索股票
    GET_QUOTE,      // 查询行情
    MANAGE_WATCHLIST, // 管理自选
    CHAT            // 闲聊
}

IntentClassifier.classify(userMessage);
```

---

#### 任务21: 澄清对话 (2天)
**目标**: 当信息不足时主动询问

**实施方案**:
```
用户: 帮我搜索新闻
Agent: 好的，请问您想搜索什么关键词的新闻？

用户: 白酒相关的
Agent: [调用 searchNews("白酒", 10)]
      找到以下白酒相关新闻...
```

---

## ⏱️ Phase 3 时间规划

| 阶段 | 任务 | 工作量 | 时间窗口 |
|------|------|--------|---------|
| 3.1 工具调用 | 任务14-17 | 8天 | Week 8-9 |
| 3.2 上下文记忆 | 任务18-19 | 5天 | Week 10 |
| 3.3 多轮对话 | 任务20-21 | 4天 | Week 10-11 |
| **总计** | **8个任务** | **17天** | **4周** |

---

## 🎯 当前状态

- **Phase 1**: ✅ 100% 完成
- **Phase 2**: ✅ 100% 完成
- **Phase 3**: 准备启动
- **下一个任务**: 任务14 - 诊股工具

---

## 💡 实施建议

### 优先级排序
1. **任务14 (诊股)** — 核心功能，优先实现
2. **任务15 (搜索)** — 高频需求
3. **任务18 (上下文)** — 提升体验
4. **任务16-17** — 补充功能

### 技术选型
- **工具注册**: 注解 + 反射 or 手动注册
- **LLM**: DeepSeek 已支持 Function Calling
- **上下文**: 内存 + Redis (可选)

---

## 🚀 准备开始

**建议**: 先实现任务14 (诊股工具)，这是对话式 Agent 的核心能力。

**预计工作量**: 3天

---

**准备好开始任务14吗？🚀**
