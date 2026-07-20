# Phase 3 任务18-19: 上下文管理和智能引用 - 完成报告

> 执行日期: 2026-07-05  
> 状态: ✅ 完成

---

## 🎯 目标

实现对话上下文管理和智能引用，支持多轮对话

---

## ✅ 完成内容

### 1. ConversationContext (核心)

**功能**: 管理单个会话的状态

```java
public class ConversationContext {
    // 会话ID
    private final String sessionId;
    
    // 消息历史
    private final List<Message> history;
    
    // 会话状态 (currentStock, currentMarket, etc.)
    private final Map<String, Object> state;
    
    // 提及的股票
    private final Set<String> mentionedStocks;
    
    // 时间戳
    private Instant createdAt;
    private Instant lastAccessAt;
}
```

**核心方法**:
- `addMessage()` - 添加消息到历史
- `getHistory()` - 获取历史消息
- `setState()/getState()` - 管理会话状态
- `getCurrentStock()` - 获取当前关注的股票
- `getMentionedStocks()` - 获取所有提及的股票
- `isExpired()` - 检查是否过期 (30分钟)

---

### 2. PronounResolver (智能引用)

**功能**: 解析代词和引用

```java
public class PronounResolver {
    // 解析代词
    public static String resolve(String message, ConversationContext ctx);
    
    // 提取股票代码
    public static List<String> extractStockCodes(String message);
    
    // 检查是否包含代词
    public static boolean containsPronouns(String message);
}
```

**支持的引用**:
| 代词 | 含义 | 解析结果 |
|------|------|---------|
| 它 | 当前股票 | → currentStock |
| 这只股票 | 当前股票 | → currentStock |
| 上一个 | 前一只股票 | → previous stock |
| 前一只 | 前一只股票 | → previous stock |

---

### 3. ContextManager (管理器)

**功能**: 管理多个会话上下文

```java
public class ContextManager {
    private final Map<String, ConversationContext> contexts;
    
    // 获取或创建上下文
    public ConversationContext getOrCreate(String sessionId);
    
    // 清理过期上下文
    public int cleanupExpired();
    
    // 获取活跃数量
    public int getActiveCount();
}
```

---

## 🎨 多轮对话示例

### 示例1: 代词引用
```
用户: 茅台怎么看
Agent: [保存 currentStock = "600519"]
      根据AI诊断，茅台基本面稳健...

用户: 它的PE是多少
Agent: [解析] "它" → "600519"
      [调用] getQuote("600519", "CN")
      茅台当前PE为35.6倍

用户: 把它加入自选
Agent: [解析] "它" → "600519"
      [调用] manageWatchlist("add", "600519", "CN")
      好的，已将茅台加入自选股
```

### 示例2: 上下文切换
```
用户: 看看600519
Agent: [设置] currentStock = "600519"
      贵州茅台当前价格...

用户: 再看看AAPL
Agent: [设置] currentStock = "AAPL"
      苹果公司当前价格...

用户: 上一个怎么样
Agent: [解析] "上一个" → "600519"
      茅台表现优秀...
```

### 示例3: 实体自动提取
```
用户: 帮我看看600519和AAPL的行情
Agent: [提取] stocks = ["600519", "AAPL"]
      [设置] currentStock = "600519"
      [设置] mentionedStocks = ["600519", "AAPL"]
      
      茅台: 1680.5 (+0.92%)
      苹果: 185.23 (+1.15%)

用户: 第一个加入自选
Agent: [引用] "第一个" → "600519"
      已将茅台加入自选股
```

---

## 📋 实体自动提取

### 提取规则
```java
// CN股票: 6位数字
Pattern.compile("\\b(\\d{6})\\b")
// 匹配: 600519, 000858

// US股票: 2-5位大写字母
Pattern.compile("\\b([A-Z]{2,5})\\b")
// 匹配: AAPL, TSLA, GOOGL

// 过滤常见词
commonWords = ["THE", "AND", "OR", ...]
```

### 自动设置
```java
// 首次提及自动设置为 currentStock
if (getCurrentStock() == null) {
    setCurrentStock(extracted);
    setCurrentMarket(guessMarket(extracted));
}

// 记录所有提及
mentionedStocks.add(extracted);
```

---

## 🔄 消息流程

### 接收消息
```
1. 用户发送消息
    ↓
2. ContextManager.getOrCreate(sessionId)
    ↓
3. 检查是否包含代词
    ↓
4. PronounResolver.resolve(message, context)
    ↓
5. 提取实体并更新 context
    ↓
6. 添加到历史
    ↓
7. 调用 LLM 处理
```

### 发送响应
```
1. LLM 生成响应
    ↓
2. 添加 Assistant 消息到历史
    ↓
3. 更新 lastAccessAt
    ↓
4. 返回给用户
```

---

## 💡 设计亮点

### 1. 线程安全
```java
// 使用并发集合
private final List<Message> history = 
    Collections.synchronizedList(new ArrayList<>());

private final Map<String, Object> state = 
    new ConcurrentHashMap<>();

private final Set<String> mentionedStocks = 
    ConcurrentHashMap.newKeySet();
```

### 2. 自动过期
```java
// 30分钟无活动自动过期
public boolean isExpired() {
    return Instant.now().isAfter(
        lastAccessAt.plusSeconds(1800)
    );
}

// 定期清理
contextManager.cleanupExpired();
```

### 3. 智能实体提取
```java
// 消息添加时自动提取实体
private void extractEntities(Message message) {
    // 提取股票代码
    // 自动设置 currentStock
    // 记录到 mentionedStocks
}
```

### 4. 灵活状态管理
```java
// 通用 key-value 存储
context.setState("key", value);
Object val = context.getState("key");

// 预定义快捷方法
context.setCurrentStock("600519");
String stock = context.getCurrentStock();
```

---

## 📊 测试覆盖

### 单元测试 (10个)

| 测试 | 覆盖内容 |
|------|---------|
| testContextState | 状态管理 |
| testMessageHistory | 消息历史 |
| testEntityExtraction | 实体提取 |
| testPronounResolution | 代词解析 |
| testPreviousStockResolution | 上一个引用 |
| testStockCodeExtraction | 代码提取 |
| testContainsPronouns | 代词检测 |
| testContextMetadata | 元数据 |
| testContextExpiration | 过期检查 |
| testContextManager | 管理器 |

---

## 🚀 集成示例

### ChatAgent 集成
```java
public class ChatAgent {
    private final ContextManager contextManager;
    private final ToolRegistry toolRegistry;
    private final LlmClient llm;
    
    public String chat(String sessionId, String message) {
        // 1. 获取上下文
        var context = contextManager.getOrCreate(sessionId);
        
        // 2. 解析代词
        if (PronounResolver.containsPronouns(message)) {
            message = PronounResolver.resolve(message, context);
        }
        
        // 3. 添加到历史
        context.addMessage(new Message(Role.USER, message));
        
        // 4. 调用 LLM
        var history = context.getHistory(10); // 最近10条
        var response = llm.chat(history, toolRegistry.toOpenAIFormat());
        
        // 5. 处理工具调用
        while (response.hasToolCalls()) {
            for (var call : response.toolCalls()) {
                String result = toolRegistry.invoke(call.name(), call.arguments());
                history.add(new ToolMessage(call.id(), result));
            }
            response = llm.chat(history);
        }
        
        // 6. 添加响应到历史
        context.addMessage(new Message(Role.ASSISTANT, response.content()));
        
        return response.content();
    }
}
```

---

## 📈 Phase 3 进度

| # | 任务 | 状态 | 工作量 |
|---|------|------|--------|
| 14 | 诊股工具 | ✅ | 3天 |
| 15 | 搜索工具 | ✅ | 2天 |
| 16 | 自选股管理 | ✅ | 2天 |
| 17 | 行情查询 | ✅ | 1天 |
| 18 | 上下文管理 | ✅ | 3天 |
| 19 | 智能引用 | ✅ | 2天 |
| 20 | 意图识别 | ⏭️ | 2天 |
| 21 | 澄清对话 | ⏭️ | 2天 |

**已完成**: 6/8 任务 (13/17天)  
**进度**: 75%

---

## 🎊 任务18-19完成

**状态**: ✅ 完成  
**工作量**: 5天  
**新增代码**: ~500行  
**测试**: 10个

---

## ⏭️ 下一步

### 任务20: 意图识别
分类用户意图 (诊股/搜索/查询/闲聊)

### 任务21: 澄清对话
信息不足时主动询问

---

**准备好继续吗？🚀**
