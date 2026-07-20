# Freeway-Agent 基础夯实与稳步推进计划

> 制定日期: 2026-07-05  
> 目标: 在现有架构基础上修复缺陷、补全基础设施，为对话式Agent和后续功能打好地基

---

## 🎯 指导原则

1. **稳定性优先** — 先修复已知问题，再添加新功能
2. **文档先行** — 补全缺失的边界说明和使用规范
3. **渐进式改进** — 小步快跑，每个改进可独立上线
4. **可观测性** — 增加监控指标，问题可定位
5. **向后兼容** — 不破坏现有API和存储格式

---

## 📋 Phase 1: 基础加固 (优先级 P0，1-2周)

### 1.1 数据层加固

#### ✅ 任务1: 引入Caffeine管理内存缓存
**问题**: `LocalDataStore.searchCache` 无界Map可能OOM  
**方案**: 
```java
// 替换 ConcurrentHashMap 为 Caffeine Cache
private final Cache<String, SearchEntry> searchCache = Caffeine.newBuilder()
    .maximumSize(10_000)
    .expireAfterWrite(Duration.ofMinutes(30))
    .recordStats()  // 可观测性
    .build();
```
**工作量**: 0.5天  
**验证**: 长时间运行内存稳定

---

#### ✅ 任务2: 交易日校准逻辑
**问题**: 回测模式周末/节假日查询返回空数据  
**方案**:
```java
// 新增 TradingCalendar 工具类
class TradingCalendar {
    // CN: 读取新浪/东财交易日历API
    // US: 排除周末 + NYSE假期
    // HK: 排除周末 + HKEX假期
    LocalDate adjustToLastTradingDay(LocalDate date, Market market);
    boolean isTradingDay(LocalDate date, Market market);
}

// LocalDataStore.loadKline() 中调用
var ref = session.asOfDate() != null 
    ? TradingCalendar.adjustToLastTradingDay(session.asOfDate(), market)
    : LocalDate.now();
```
**工作量**: 1天 (包含API对接)  
**验证**: 回测周六日期不返回空

---

#### ✅ 任务3: JSONL写入队列化
**问题**: 并发append同一文件可能行交错  
**方案**:
```java
// 每个Cache持有单线程Executor
private final ExecutorService writeExecutor = 
    Executors.newSingleThreadExecutor();

public void append(...) {
    writeExecutor.submit(() -> {
        try (var writer = Files.newBufferedWriter(file(code), 
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            writer.write(line);
            writer.newLine();
        }
    });
}
```
**工作量**: 0.5天  
**验证**: 并发诊断多股不出现损坏JSONL

---

#### ✅ 任务4: DataSession线程安全性文档
**问题**: 注释说"单线程访问"但用了ConcurrentHashMap，语义不清  
**方案**:
```java
/**
 * Per-diagnosis data session — caches resolved DataItems.
 * 
 * <p><b>Thread safety</b>: Safe for concurrent reads from multiple
 * analyst nodes during DAG fork-join execution. The {@code resolved}
 * map uses ConcurrentHashMap to allow parallel query() calls.
 * 
 * <p>Lifecycle: created by LocalDataStore.newSession(), discarded
 * after diagnosis completes (no cross-diagnosis sharing).
 */
public class DataSession { ... }
```
**工作量**: 0.2天  
**验证**: Code review通过

---

### 1.2 配置管理统一

#### ✅ 任务5: 配置集中到 config.json
**问题**: 配置散落在env/sysprop/ProfileStore/ConfigStore  
**方案**:
```json
// ~/.freeway-agent/config.json (统一配置文件)
{
  "llm": {
    "apiKey": "sk-xxx",
    "baseUrl": "https://api.deepseek.com/v1",
    "fastModel": "deepseek-v4-flash",
    "deepModel": "deepseek-v4-pro",
    "backupUrl": null
  },
  "diagnosis": {
    "debateRounds": 3,
    "riskRounds": 2,
    "defaultMode": "full",
    "maxConcurrent": 3
  },
  "profile": {
    "investStyle": "valueContrarian",
    "capital": 500000,
    "maxPositionPct": 20,
    "horizon": "中长期"
  },
  "data": {
    "collectionSchedule": "0 30 15 * * ?",
    "watchlistMaxSize": 50,
    "klineDays": 250
  },
  "infoway": {
    "apiKey": null,
    "enabled": false
  }
}
```

**实现**:
```java
// 新增 ConfigLoader 统一读取
class ConfigLoader {
    private static final Path CONFIG_FILE = 
        Path.of(System.getProperty("user.home"), ".freeway-agent", "config.json");
    
    // 优先级: config.json > env > 默认值
    static String get(String path, String defaultValue) {
        // path = "llm.apiKey"
        var fromFile = readFromJson(CONFIG_FILE, path);
        if (fromFile != null) return fromFile;
        
        var envKey = path.toUpperCase().replace(".", "_");
        var fromEnv = System.getenv(envKey);
        if (fromEnv != null) return fromEnv;
        
        return defaultValue;
    }
}
```
**工作量**: 1天  
**验证**: 修改config.json无需重启生效

---

### 1.3 可观测性增强

#### ✅ 任务6: MetricsCollector + EventBus (已完成 2026-07-05)
**目标**: 通过EventBus解耦业务逻辑与监控，暴露核心指标到 `/api/metrics`  
**方案**:
```java
// MetricsCollector — 通过EventBus订阅MetricEvent
class MetricsCollector {
    @Inject
    public MetricsCollector(EventBus bus) {
        bus.subscribe(MetricEvent.CacheHit.class, this::onCacheHit);
        bus.subscribe(MetricEvent.CacheMiss.class, this::onCacheMiss);
        bus.subscribe(MetricEvent.AdapterLatency.class, this::onAdapterLatency);
        bus.subscribe(MetricEvent.DiagnosisStarted.class, this::onDiagnosisStarted);
        bus.subscribe(MetricEvent.DiagnosisSuccess.class, this::onDiagnosisSuccess);
        bus.subscribe(MetricEvent.DiagnosisFailure.class, this::onDiagnosisFailure);
        // ...
    }
    
    public Map<String, Object> report() {
        // 返回聚合指标
    }
}

// 业务代码仅需发布事件
eventBus.publish(new MetricEvent.CacheHit("session", key));
eventBus.publish(new MetricEvent.DiagnosisSuccess(code, market, durationMs));
```

**已实现**:
- ✅ MetricsCollector核心类（223行）
- ✅ MetricEvent封装8种事件（CacheHit/Miss, AdapterLatency, Diagnosis事件等）
- ✅ MetricsHandler HTTP端点（GET /api/metrics）
- ✅ 集成到LocalDataStore（缓存事件）
- ✅ 集成到DataCollector（数据采集事件）
- ✅ 集成到AnalyseGraph（诊断事件）
- ✅ 5个单元测试（100%通过）

**验证结果**:
- ✅ 编译通过（零错误）
- ✅ 49/49测试通过
- ✅ `/api/metrics` 返回完整JSON（缓存/诊断/适配器/LLM指标）

**详细文档**: 参见 `TASK6_COMPLETE.md`

**工作量**: 1天（实际）  

---

#### ✅ 任务7: 结构化日志 + MDC (已完成 2026-07-05)
**目标**: 通过MDC实现结构化日志，全链路追踪单次诊断  
**方案**:
```java
// DiagnosticContext — 已实现的MDC工具类
class DiagnosticContext {
    static void set(String code, String market) {
        String diagId = UUID.randomUUID().toString().substring(0, 8);
        MDC.put("code", code);
        MDC.put("market", market);
        MDC.put("diagId", diagId);
    }
    static void clear() { /* 清除MDC */ }
}

// 集成到AnalyseGraph
private DiagnosisResult runGraph(...) {
    DiagnosticContext.set(code, market.name());
    try {
        // 诊断DAG执行 — 所有24个节点的日志自动包含MDC
    } finally {
        DiagnosticContext.clear();
    }
}
```

**日志输出**:
```
15:30:45.123 INFO  [code=600519 market=CN diagId=a1b2c3d4] AnalyseGraph - Starting diagnosis
15:30:46.234 INFO  [code=600519 market=CN diagId=a1b2c3d4] MarketAnalyst - Computing indicators
```

**已实现**:
- ✅ DiagnosticContext工具类（125行，已存在）
- ✅ 集成到AnalyseGraph（诊断流程全链路追踪）
- ✅ 集成到DataCollector（数据采集追踪）
- ✅ 7个单元测试（100%通过）
- ✅ 使用Freeway的JULMDCAdapter（不是Logback）

**验证结果**:
- ✅ 编译通过（零错误）
- ✅ 56/56测试通过（新增7个测试）
- ✅ 日志自动包含MDC上下文

**详细文档**: 参见 `TASK7_COMPLETE.md`

**工作量**: 0.5天（实际）  

---

#### 🔲 任务8: 异常处理审计
**问题**: 部分 `catch (Exception ignored)` 吞掉了重要错误  
**方案**:
```java
// 审计规则:
// 1. 只有预期的recoverable错误可以catch ignored (如缓存文件不存在)
// 2. 非预期错误必须LOG.warn或抛出
// 3. 网络超时等外部错误可以catch + metrics计数

// Before (不好)
try {
    var data = adapter.fetch(...);
} catch (Exception ignored) {}  // ❌ 吞掉所有错误

// After (好)
try {
    var data = adapter.fetch(...);
} catch (IOException e) {
    LOG.warn("Adapter {} fetch failed: {}", name, e.getMessage());
    metrics.adapterFailures.increment(name);
} catch (Exception e) {
    LOG.error("Unexpected error in adapter {}", name, e);
    throw e;  // 非预期错误不能吞
}
```
**工作量**: 1天 (code review + 修复)  
**验证**: 生产环境无silent failure

---

## 📋 Phase 2: 基础设施补全 (优先级 P1，2-3周)

### 2.1 前端基础完善

#### ✅ 任务9: 前端组件化重构
**问题**: App.vue 800行单组件，可维护性差  
**方案**:
```
freeway-agent-web/src/
├── App.vue                      # 主框架 (~150行)
├── components/
│   ├── MarketTabs.vue           # 市场切换
│   ├── QuoteTable.vue           # 行情表格
│   ├── DiagnosisPanel.vue       # 诊断结果
│   ├── DiagnosisProgress.vue    # 进度时间线
│   ├── KLineChart.vue           # K线图 (已有)
│   ├── ChatView.vue             # 对话界面 (已有)
│   ├── MemoryPanel.vue          # 记忆反思
│   └── HealthIndicator.vue      # 健康状态
├── composables/
│   ├── useDiagnosis.ts          # 诊断逻辑
│   ├── useQuotes.ts             # 行情逻辑
│   └── useChat.ts               # 对话逻辑
└── stores/
    └── market.ts                # Pinia store (已有)
```
**工作量**: 2天  
**验证**: 功能无回归，代码可读性提升

---

#### ✅ 任务10: ChatView UI 实现
**目标**: 完成对话界面基础UI  
**方案**:
```vue
<template>
  <div class="chat-container">
    <!-- 消息列表 -->
    <div class="chat-messages" ref="messagesRef">
      <div v-for="msg in messages" :key="msg.id" 
           :class="['chat-msg', msg.role]">
        <div class="msg-content">{{ msg.content }}</div>
        <div class="msg-time">{{ formatTime(msg.time) }}</div>
      </div>
      <div v-if="typing" class="chat-typing">AI思考中...</div>
    </div>
    
    <!-- 输入框 -->
    <div class="chat-input">
      <NInput v-model:value="input" 
              placeholder="输入消息..."
              @keyup.enter="send"
              :disabled="typing" />
      <NButton @click="send" :loading="typing">发送</NButton>
    </div>
  </div>
</template>
```
**工作量**: 1天  
**验证**: 可完成一次简单对话

---

### 2.2 API规范化

#### ✅ 任务11: OpenAPI文档生成
**目标**: 自动生成API文档  
**方案**:
```java
// 方案1: 手写 openapi.yaml (推荐，简单)
openapi: 3.0.0
info:
  title: Freeway Agent API
  version: 0.0.10
paths:
  /api/analysis/{code}:
    get:
      summary: 全量诊断
      parameters:
        - name: code
          in: path
          required: true
          schema: {type: string}
        - name: mode
          in: query
          schema: {type: string, enum: [light, medium, full]}
      responses:
        200:
          description: 诊断结果
          content:
            application/json:
              schema: {$ref: '#/components/schemas/DiagnosisResult'}

// 方案2: 用 Freeway-OpenAPI 插件 (如果有)
```
**工作量**: 1天  
**验证**: Swagger UI 可交互测试

---

#### ✅ 任务12: API版本化准备
**目标**: 为未来API变更做准备  
**方案**:
```java
// 当前路由: /api/analysis/{code}
// 未来可演进为: /api/v1/analysis/{code}

// 增加 ApiVersion 枚举
enum ApiVersion {
    V1("/api/v1"),
    LATEST("/api");  // 指向最新版
}

// Route注册时带版本
routes.add(Route.get("/api/analysis/{code}", ...));
routes.add(Route.get("/api/v1/analysis/{code}", ...));  // 别名
```
**工作量**: 0.5天  
**验证**: 两个路径返回相同结果

---

### 2.3 测试体系建设

#### ✅ 任务13: 关键路径集成测试
**目标**: 覆盖核心流程  
**方案**:
```java
// 测试1: 数据层 — Cache-or-Fetch
@Test
void testCacheOrFetch() {
    var store = new LocalDataStore(...);
    var session = store.newSession("600519", CN, null);
    
    // 首次查询 — 直播
    var items1 = store.query(session, DataSpec.of(QUOTE, REALTIME));
    assertThat(items1).isNotEmpty();
    
    // 二次查询 — 缓存
    var items2 = store.query(session, DataSpec.of(QUOTE, REALTIME));
    assertThat(items2).isSameAs(items1);  // 引用相同，证明缓存
}

// 测试2: 回测模式
@Test
void testBacktestAsOfDate() {
    var asOf = LocalDate.of(2026, 1, 15);
    var session = store.newSession("600519", CN, asOf);
    
    var news = store.query(session, DataSpec.of(NEWS, NEWS_CYCLE));
    // 验证所有新闻日期 <= 2026-01-15
    assertThat(news).allMatch(item -> 
        parseDate(item).isBefore(asOf.plusDays(1)));
}

// 测试3: 诊断全流程 (Mock LLM)
@Test
void testFullDiagnosis() {
    var mockLlm = mock(LlmClient.class);
    when(mockLlm.chat(...)).thenReturn("买入");
    
    var graph = new AnalyseGraph(mockLlm, ...);
    var result = graph.diagnose("600519", CN);
    
    assertThat(result.decision()).isIn(Decision.values());
    assertThat(result.analystReports()).hasSize(7);
}
```
**工作量**: 2天  
**验证**: CI自动运行，覆盖率 >50%

---

## 📋 Phase 3: 体验优化 (优先级 P2，2-3周)

### 3.1 已知问题修复

#### ✅ 任务14: GubaSentimentAdapter替换
**问题**: IP黑名单导致情绪数据缺失  
**方案**:
```java
// 方案1: 用雪球情绪替代 (已有XueqiuClient，credibility提升到7)
// 方案2: 爬取东方财富股吧 (需逆向其API)
// 方案3: 购买第三方情绪API (如Infoway)

// 推荐方案1 — 零成本
b.contribute(SourceAdapter.class)
  .remove("guba-sentiment")  // 移除
  .add(new XueqiuSentimentAdapter(...));  // credibility 7
```
**工作量**: 0.5天  
**验证**: SentimentAnalyst报告包含雪球数据

---

#### ✅ 任务15: 健康检查多市场探针
**问题**: healthCheck()用600519查所有市场  
**方案**:
```java
public Map<DataTopic, Boolean> healthCheck() {
    var probes = Map.of(
        Market.CN, "600519",
        Market.US, "AAPL",
        Market.HK, "00700"
    );
    var result = new LinkedHashMap<DataTopic, Boolean>();
    for (var topic : DataTopic.values()) {
        boolean ok = false;
        for (var market : topic.supportedMarkets()) {
            var code = probes.get(market);
            if (!fetch(topic, code, market).isEmpty()) {
                ok = true;
                break;
            }
        }
        result.put(topic, ok);
    }
    return result;
}
```
**工作量**: 0.3天  
**验证**: US/HK健康状态正确

---

### 3.2 用户体验提升

#### ✅ 任务16: 自选股导入/导出
**目标**: 支持批量操作  
**方案**:
```java
// POST /api/watchlist/{market}/import
{
  "codes": ["600519", "000858", "601318"],
  "replace": false  // true=替换, false=追加
}

// GET /api/watchlist/{market}/export
// 返回 CSV
600519,贵州茅台
000858,五粮液
601318,中国平安
```
**工作量**: 0.5天  
**验证**: 导入50只自选无报错

---

#### ✅ 任务17: 诊断历史日期筛选
**目标**: 前端增加日期范围选择器  
**方案**:
```vue
<!-- 诊断历史面板 -->
<NSpace>
  <NDatePicker v-model:value="dateRange" type="daterange" />
  <NButton @click="loadHistory">查询</NButton>
</NSpace>

<NDataTable :data="filteredHistory" :columns="historyColumns" />
```
**工作量**: 0.5天  
**验证**: 可查看指定日期范围的诊断记录

---

## 📋 Phase 4: 对话式Agent实施 (优先级 P3，2-3周)

**前置条件**: Phase 1-3 完成 ✅

### 4.1 核心逻辑实现

#### ✅ 任务18: ProfileGuidanceAgent
**参考**: PROJECT_ANALYSIS.md 方案A  
**工作量**: 1.5天

#### ✅ 任务19: StyleMatcher
**工作量**: 1天

#### ✅ 任务20: StyleBasedStockPicker
**工作量**: 1天

### 4.2 前端集成

#### ✅ 任务21: ChatView画像引导UI
**工作量**: 1天

#### ✅ 任务22: 推荐卡片 + 一键加自选
**工作量**: 0.5天

---

## 📊 总体时间表

| 阶段 | 工作量 | 时间窗口 | 可交付成果 |
|------|--------|---------|-----------|
| **Phase 1: 基础加固** | 5天 | Week 1-2 | 数据层稳定性提升、配置统一、可观测性 |
| **Phase 2: 基础设施** | 6天 | Week 3-4 | 前端重构、API文档、测试覆盖 |
| **Phase 3: 体验优化** | 2天 | Week 5 | 已知问题修复、用户体验提升 |
| **Phase 4: 对话Agent** | 5天 | Week 6-7 | 画像引导+选股推荐完整闭环 |
| **总计** | **18天** | **7周** | 全面夯实基础 + Agent功能上线 |

---

## 🎯 里程碑检查点

### Milestone 1: 基础稳固 (Week 2末)
- ✅ 缓存无OOM风险
- ✅ 回测周末不返回空
- ✅ 配置统一到config.json
- ✅ 关键指标可查看

### Milestone 2: 基础设施完备 (Week 4末)
- ✅ 前端组件化完成
- ✅ API文档可查阅
- ✅ 核心路径有测试
- ✅ ChatView基础UI可用

### Milestone 3: 用户体验提升 (Week 5末)
- ✅ 情绪数据完整
- ✅ 自选股可批量导入
- ✅ 诊断历史可筛选

### Milestone 4: Agent功能上线 (Week 7末)
- ✅ 用户可通过对话完成画像
- ✅ 系统推荐3只股票
- ✅ 一键加自选并诊股
- ✅ 完整闭环体验

---

## 🔄 持续改进机制

### 每周回顾
- **周一**: 回顾上周完成情况，调整本周优先级
- **周五**: 提交代码，更新进度，准备下周任务

### 质量门禁
- 每个任务完成后必须:
  1. 自测通过 ✅
  2. Code review通过 ✅
  3. 相关文档更新 ✅
  4. 集成测试通过 (如有) ✅

### 风险管理
- **技术风险**: 优先做PoC验证
- **时间风险**: 每周末评估进度，及时调整
- **质量风险**: 不降低标准，宁可延期不降质

---

## 📝 总结

这个计划的核心思想是：

1. **Phase 1-3 是地基** — 不做这些，后面功能越多技术债越重
2. **Phase 4 是首个上层建筑** — 地基稳了再盖房子
3. **每个任务可独立上线** — 不会出现"做了一半无法验证"的情况
4. **总工作量18天** — 按每周5个工作日，约7周完成全部

完成后你将拥有：
- ✅ 生产级数据架构 (无内存泄漏、无silent failure)
- ✅ 完善的基础设施 (配置/监控/日志/测试/文档)
- ✅ 优秀的用户体验 (前端重构+已知问题修复)
- ✅ 对话式Agent MVP (画像引导+选股推荐)

**建议**: 严格按Phase 1→2→3→4顺序执行，不要跳跃。地基不牢，后面越快越危险。

你觉得这个计划如何？需要调整优先级或增删任务吗？
