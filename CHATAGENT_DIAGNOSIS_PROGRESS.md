# ChatAgent诊股进度显示 - 实施方案

> 日期: 2026-07-05  
> 需求: 在Agent对话模式中诊股时显示进度和状态

---

## 🎯 需求分析

**用户期望**:
在ChatView中通过对话诊股时，需要实时显示：
- ✅ 诊断进度（0-100%）
- ✅ 当前状态（正在执行哪个分析师）
- ✅ 分析师完成状态
- ✅ 最终结果

---

## 🏗️ 现有基础设施

### 后端已有

**DiagnosisEvent**（流式事件）:
```java
public record DiagnosisEvent(
    String node,      // 节点ID
    String status,    // start/complete/error
    String label,     // 显示标签
    String message,   // 消息
    int progress,     // 进度 0-100
    Map<String, Object> extra  // 额外数据
)
```

**API端点**:
- ✅ `GET /api/analysis/{code}/stream` - SSE流式输出
- ✅ `POST /api/analysis/{code}` - 普通诊断

### 前端已有

**ChatView.vue**:
- ✅ 对话界面（560行）
- ✅ 工具调用展示
- ⚠️ 缺少进度条组件

---

## 💡 实施方案

### 方案A: ChatAgent集成流式诊断（推荐）⏱️ 0.5天

**修改ChatAgent.handleDiagnosis()**:
```java
private ChatResponse handleDiagnosis(Classification classification) {
    String code = (String) classification.entities().get("code");
    Market market = determineMarket(code);
    
    // 返回流式响应类型
    return ChatResponse.diagnosisStreaming(code, market);
}
```

**新增ChatResponse类型**:
```java
record DiagnosisStreamingResponse(
    String text,
    String code,
    Market market,
    String streamUrl  // /api/analysis/{code}/stream
) implements ChatResponse
```

**前端ChatView修改**:
```vue
// 处理诊断响应
if (response.type === 'DIAGNOSIS_STREAMING') {
  // 创建进度消息
  assistantMsg.progress = { current: 0, total: 100, status: '准备中' }
  
  // 连接SSE
  const es = new EventSource(response.streamUrl)
  es.onmessage = (e) => {
    const event = JSON.parse(e.data)
    // 更新进度
    assistantMsg.progress.current = event.progress
    assistantMsg.progress.status = event.label
  }
  es.addEventListener('result', (e) => {
    // 最终结果
    assistantMsg.content = formatResult(JSON.parse(e.data))
    es.close()
  })
}
```

---

### 方案B: 轮询进度（简化版）⏱️ 0.3天

**优点**: 实现简单  
**缺点**: 不够实时

---

## 📝 详细实施步骤（方案A）

### 1. 修改ChatAgent.java（+50行）

```java
// 在ChatAgent中添加
private ChatResponse handleDiagnosis(Classification classification) {
    String code = (String) classification.entities().get("code");
    if (code == null || code.isBlank()) {
        return ChatResponse.text("请问您想诊断哪只股票？");
    }

    Market market = determineMarket(code);
    
    // 返回流式诊断响应
    String streamUrl = String.format("/api/analysis/%s/stream?market=%s", 
        code, market.name());
    
    return ChatResponse.diagnosisStreaming(
        "正在诊断 " + code + "，请稍候...",
        code,
        market,
        streamUrl
    );
}

// ChatResponse新增
record DiagnosisStreamingResponse(
    String text,
    String code,
    Market market,
    String streamUrl
) implements ChatResponse {}

static ChatResponse diagnosisStreaming(String text, String code, 
                                       Market market, String streamUrl) {
    return new DiagnosisStreamingResponse(text, code, market, streamUrl);
}
```

### 2. 修改ChatView.vue（+80行）

**添加进度显示组件**:
```vue
<template>
  <div class="chat-bubble">
    <!-- 进度条 -->
    <div v-if="m.progress" class="diagnosis-progress">
      <div class="progress-header">
        <span class="progress-icon">🔍</span>
        <span class="progress-status">{{ m.progress.status }}</span>
        <span class="progress-percent">{{ m.progress.current }}%</span>
      </div>
      <NProgress
        type="line"
        :percentage="m.progress.current"
        :show-indicator="false"
        :height="4"
        status="info"
      />
      <div v-if="m.progress.analysts" class="analysts-list">
        <div 
          v-for="analyst in m.progress.analysts" 
          :key="analyst.name"
          :class="['analyst-item', analyst.status]"
        >
          <span class="analyst-icon">
            {{ analyst.status === 'done' ? '✅' : 
               analyst.status === 'running' ? '⏳' : '⏸️' }}
          </span>
          <span class="analyst-name">{{ analyst.name }}</span>
        </div>
      </div>
    </div>
    
    <!-- 原有内容显示 -->
    <div v-if="m.content" v-html="renderMarkdown(m.content)" />
  </div>
</template>

<script setup>
import { NProgress } from 'naive-ui'

interface ChatMsg {
  role: 'user' | 'assistant'
  content: string
  timestamp: number
  progress?: {
    current: number
    total: number
    status: string
    analysts?: Array<{name: string, status: string}>
  }
}

async function sendMessage() {
  // ... 现有代码 ...
  
  try {
    const res = await fetch('/api/chat', {
      method: 'POST',
      headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({
        userId: 'default-user',
        message: text
      })
    })
    
    const data = await res.json()
    
    if (data.type === 'DIAGNOSIS_STREAMING') {
      // 处理流式诊断
      handleDiagnosisStreaming(assistantMsg, data)
    } else {
      // 普通响应
      assistantMsg.content = data.text
    }
  } catch (err) {
    assistantMsg.content = '❌ 请求失败: ' + err.message
  } finally {
    thinking.value = false
  }
}

function handleDiagnosisStreaming(msg: ChatMsg, response: any) {
  msg.progress = {
    current: 0,
    total: 100,
    status: '准备中...',
    analysts: []
  }
  
  const es = new EventSource(response.streamUrl)
  
  es.onmessage = (e) => {
    try {
      const event = JSON.parse(e.data)
      
      if (event.progress !== undefined) {
        msg.progress!.current = event.progress
        msg.progress!.status = event.label || event.message
      }
      
      // 更新分析师状态
      if (event.node && event.status) {
        updateAnalystStatus(msg.progress!.analysts!, event.node, event.status)
      }
    } catch (err) {
      console.error('Failed to parse SSE event:', err)
    }
  }
  
  es.addEventListener('result', (e) => {
    const result = JSON.parse(e.data)
    msg.content = formatDiagnosisResult(result)
    msg.progress = undefined  // 清除进度条
    thinking.value = false
    es.close()
  })
  
  es.onerror = () => {
    msg.content = '❌ 诊断过程中断'
    msg.progress = undefined
    thinking.value = false
    es.close()
  }
}

function updateAnalystStatus(analysts: any[], node: string, status: string) {
  const analystNames: Record<string, string> = {
    'catalyst': '催化剂分析师',
    'quality': '质量分析师',
    'value': '价值分析师',
    'momentum': '趋势分析师',
    'technical': '技术分析师',
    'news': '新闻分析师',
    'risk': '风险分析师'
  }
  
  const existingIndex = analysts.findIndex(a => a.name === node)
  
  if (existingIndex >= 0) {
    analysts[existingIndex].status = status
  } else if (analystNames[node]) {
    analysts.push({
      name: analystNames[node],
      status: status
    })
  }
}

function formatDiagnosisResult(result: any): string {
  return `
【${result.ticker} 诊断结果】

决策：${result.decision}
置信度：${(result.confidence * 100).toFixed(1)}%

${result.reasoning}

--- 
分析师观点：
${result.analystReports.map((r: any) => 
  `• ${r.role}: ${r.summary}`
).join('\n')}
  `.trim()
}
</script>

<style scoped>
.diagnosis-progress {
  padding: 12px;
  background: #f5f7fa;
  border-radius: 8px;
  margin-bottom: 12px;
}

.progress-header {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 13px;
}

.progress-icon {
  font-size: 16px;
}

.progress-status {
  flex: 1;
  color: #606266;
}

.progress-percent {
  color: #409eff;
  font-weight: 600;
}

.analysts-list {
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.analyst-item {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px 8px;
  background: white;
  border-radius: 4px;
  font-size: 12px;
}

.analyst-item.done {
  color: #67c23a;
}

.analyst-item.running {
  color: #409eff;
  animation: pulse 1.5s ease-in-out infinite;
}

@keyframes pulse {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.6; }
}
</style>
```

### 3. 测试流程

```bash
# 1. 启动后端
mvn -pl freeway-agent-app exec:java

# 2. 启动前端
cd freeway-agent-web && npm run dev

# 3. 测试对话诊股
输入: "600519怎么样？"
预期: 
  - 显示进度条
  - 显示当前分析师
  - 实时更新进度
  - 最终显示结果
```

---

## 📊 工作量评估

| 任务 | 工作量 | 文件 |
|------|--------|------|
| 修改ChatAgent | 0.2天 | ChatAgent.java |
| 修改ChatView | 0.3天 | ChatView.vue |
| 测试调试 | 0.1天 | - |
| **总计** | **0.6天** | **2个文件** |

---

## 🎯 预期效果

**对话流程**:
```
用户: "600519怎么样？"
  ↓
AI: 正在诊断 600519，请稍候...
  
  [进度条: 15%] 🔍 催化剂分析师
  ✅ 催化剂分析师
  ⏳ 质量分析师
  
  [进度条: 45%] 🔍 价值分析师
  ✅ 催化剂分析师
  ✅ 质量分析师
  ⏳ 价值分析师
  
  ... (其他分析师)
  
  [进度条: 100%] ✅ 诊断完成
  
AI: 【600519 诊断结果】
    决策：BUY
    置信度：85.0%
    ...
```

---

## ✅ 推荐行动

**立即执行**: 方案A（流式诊断）
- 用户体验最佳
- 利用现有SSE基础设施
- 工作量可控（0.6天）

**明日计划**:
1. 上午：实施ChatAgent流式诊断支持
2. 下午：修改ChatView进度显示
3. 测试端到端流程

---

**结论**: 现有基础设施已支持流式诊断（SSE），只需在ChatAgent和ChatView之间建立连接，即可实现进度显示。
