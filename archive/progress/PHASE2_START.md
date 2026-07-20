# Phase 2 基础设施补全 - 启动

> 开始日期: 2026-07-05  
> 前置: Phase 1 已完成 ✅

---

## 🎯 Phase 2 目标

在 Phase 1 稳定性基础上，完善基础设施，为对话式 Agent (Phase 4) 做准备。

---

## 📋 Phase 2 任务清单

### 2.1 前端基础完善 (2-3周)

#### ✅ 任务9: 前端组件化重构 (2天)
**目标**: App.vue 800行单组件拆分

**当前问题**:
- App.vue 过大，可维护性差
- 逻辑耦合，难以复用
- 状态管理分散

**实施方案**:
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

---

#### ✅ 任务10: ChatView UI 实现 (1天)
**目标**: 完成对话界面基础UI

**实施方案**:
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

---

### 2.2 API规范化 (1周)

#### ✅ 任务11: OpenAPI文档生成 (1天)
**目标**: 自动生成API文档

**实施方案**:
```yaml
# 方案1: 手写 openapi.yaml (推荐)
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
      responses:
        200:
          description: 诊断结果
          content:
            application/json:
              schema: {$ref: '#/components/schemas/DiagnosisResult'}
```

**工作量**: 1天

---

#### ✅ 任务12: API版本化准备 (0.5天)
**目标**: 为未来API变更做准备

**实施方案**:
```java
// 当前路由: /api/analysis/{code}
// 未来演进: /api/v1/analysis/{code}

enum ApiVersion {
    V1("/api/v1"),
    LATEST("/api");  // 指向最新版
}

// Route注册时带版本
routes.add(Route.get("/api/analysis/{code}", ...));
routes.add(Route.get("/api/v1/analysis/{code}", ...));  // 别名
```

**工作量**: 0.5天

---

### 2.3 测试体系建设 (1-2周)

#### ✅ 任务13: 关键路径集成测试 (2天)
**目标**: 覆盖核心流程

**实施方案**:
```java
// 测试1: 数据层 — Cache-or-Fetch
@Test
void testCacheOrFetch() {
    var store = new LocalDataStore(...);
    var session = store.newSession("600519", CN, null);
    
    var items1 = store.query(session, DataSpec.of(QUOTE, REALTIME));
    var items2 = store.query(session, DataSpec.of(QUOTE, REALTIME));
    assertThat(items2).isSameAs(items1);  // 缓存生效
}

// 测试2: 回测模式
@Test
void testBacktestAsOfDate() {
    var asOf = LocalDate.of(2026, 1, 15);
    var session = store.newSession("600519", CN, asOf);
    
    var news = store.query(session, DataSpec.of(NEWS, NEWS_CYCLE));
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

---

## 📊 Phase 2 时间规划

| 阶段 | 任务 | 工作量 | 时间窗口 |
|------|------|--------|---------|
| 2.1 前端 | 任务9-10 | 3天 | Week 5-6 |
| 2.2 API | 任务11-12 | 1.5天 | Week 6 |
| 2.3 测试 | 任务13 | 2天 | Week 6-7 |
| **总计** | **5个任务** | **6.5天** | **3周** |

---

## 🎯 当前状态

- **Phase 1**: ✅ 100% 完成
- **Phase 2**: 准备启动
- **下一个任务**: 任务9 - 前端组件化重构

---

## 💡 执行建议

### 优先级排序
1. **任务9 (前端重构)** — 为 ChatView 打好基础
2. **任务10 (ChatView UI)** — 快速验证对话体验
3. **任务13 (集成测试)** — 保证质量
4. **任务11-12 (API文档)** — 改善开发体验

### 或者调整优先级
如果想先验证核心功能，可以：
1. 任务10 (ChatView UI) — 先做 UI
2. 任务9 (前端重构) — 再重构
3. 任务13 (测试) — 保证质量

---

**准备好开始任务9吗？还是想调整 Phase 2 的任务优先级？**
