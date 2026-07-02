<template>
  <div class="chat-container">
    <!-- Messages -->
    <div class="chat-messages" ref="msgContainer">
      <div v-for="(m, i) in messages" :key="i" :class="['chat-msg', m.role]">
        <div class="chat-avatar">{{ m.role === 'user' ? '👤' : '🤖' }}</div>
        <div class="chat-bubble">
          <div v-if="m.role === 'assistant'" class="chat-content" v-html="renderMarkdown(m.content)" />
          <div v-else class="chat-content">{{ m.content }}</div>
          <!-- Tool call cards -->
          <div v-if="m.tools?.length" class="tool-cards">
            <div v-for="t in m.tools" :key="t.name" class="tool-card">
              <span class="tool-icon">🔧</span>
              <span class="tool-name">{{ toolLabel(t.name) }}</span>
              <span v-if="t.status==='running'" class="tool-status running">执行中...</span>
              <span v-else-if="t.status==='done'" class="tool-status done">✓</span>
              <span v-else class="tool-status error">✗</span>
            </div>
          </div>
        </div>
      </div>
      <!-- Typing indicator -->
      <div v-if="thinking" class="chat-msg assistant">
        <div class="chat-avatar">🤖</div>
        <div class="chat-bubble thinking"><span class="dot">●</span><span class="dot">●</span><span class="dot">●</span></div>
      </div>
    </div>

    <!-- Input area -->
    <div class="chat-input-area">
      <NInput v-model:value="inputText" type="textarea" :autosize="{minRows:1,maxRows:3}"
        placeholder="输入消息... 例如: 茅台怎么看 / 把600519加入自选 / 最近白酒板块什么情况"
        @keydown.enter.exact.prevent="sendMessage"
        :disabled="thinking" />
      <NButton type="primary" @click="sendMessage" :loading="thinking" :disabled="!inputText.trim()" size="small">
        发送
      </NButton>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, nextTick } from 'vue'
import { NInput, NButton } from 'naive-ui'

interface ChatMsg {
  role: 'user' | 'assistant'
  content: string
  tools?: { name: string; status: string }[]
}

const messages = ref<ChatMsg[]>([])
const inputText = ref('')
const thinking = ref(false)
const sessionId = ref('')
const msgContainer = ref<HTMLElement>()

// Welcome message
messages.value.push({
  role: 'assistant',
  content: '你好！我是 Freeway Agent。可以帮你诊股、搜索新闻、管理自选、查看行情。试试输入「茅台怎么看」或「把600519加入自选」。'
})

function toolLabel(name: string): string {
  const map: Record<string, string> = {
    runDiagnosis: '诊股分析', searchNews: '新闻搜索',
    searchStock: '股票搜索', getQuote: '行情查询',
    manageWatchlist: '自选管理', checkPortfolio: '组合查询'
  }
  return map[name] || name
}

async function sendMessage() {
  const text = inputText.value.trim()
  if (!text || thinking.value) return
  inputText.value = ''

  const userMsg: ChatMsg = { role: 'user', content: text }
  messages.value.push(userMsg)
  scrollDown()

  thinking.value = true
  const assistantMsg: ChatMsg = { role: 'assistant', content: '', tools: [] }
  messages.value.push(assistantMsg)

  const url = `/api/chat?message=${encodeURIComponent(text)}`
    + (sessionId.value ? `&session=${sessionId.value}` : '')

  const es = new EventSource(url)
  let currentTool = ''

  es.onmessage = (e) => {
    try {
      const evt = JSON.parse(e.data)
      switch (evt.type) {
        case 'session':
          sessionId.value = evt.session
          break
        case 'tool_start':
          currentTool = evt.tool
          assistantMsg.tools!.push({ name: evt.tool, status: 'running' })
          break
        case 'tool_result':
          const idx = assistantMsg.tools!.findIndex(t => t.name === (evt.tool || currentTool))
          if (idx >= 0) assistantMsg.tools![idx].status = evt.error ? 'error' : 'done'
          break
        case 'text':
          assistantMsg.content += evt.content
          scrollDown()
          break
        case 'error':
          assistantMsg.content = evt.content
          es.close()
          break
      }
    } catch (_) {}
  }

  es.onerror = () => {
    es.close()
    thinking.value = false
    if (!assistantMsg.content && !assistantMsg.tools?.length) {
      assistantMsg.content = '抱歉，连接中断，请重试。'
    }
  }
}

function scrollDown() {
  nextTick(() => {
    const el = msgContainer.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function renderMarkdown(text: string): string {
  if (!text) return ''
  return text
    .replace(/\*\*(.+?)\*\*/g, '<b>$1</b>')
    .replace(/\n\n/g, '<br><br>')
    .replace(/\n/g, '<br>')
    .replace(/🟢/g, '<span style="color:#18a058">🟢</span>')
    .replace(/🔴/g, '<span style="color:#d03050">🔴</span>')
    .replace(/🟡/g, '<span style="color:#f0a020">🟡</span>')
}
</script>

<style scoped>
.chat-container {
  display: flex; flex-direction: column; height: calc(100vh - 160px);
  background: #1a1a2e; border-radius: 8px;
}
.chat-messages {
  flex: 1; overflow-y: auto; padding: 16px;
  display: flex; flex-direction: column; gap: 12px;
}
.chat-msg { display: flex; gap: 10px; max-width: 90%; }
.chat-msg.user { align-self: flex-end; flex-direction: row-reverse; }
.chat-msg.assistant { align-self: flex-start; }
.chat-avatar { width: 32px; height: 32px; border-radius: 50%; background: #333;
  display: flex; align-items: center; justify-content: center; font-size: 16px; flex-shrink: 0; }
.chat-bubble { padding: 10px 14px; border-radius: 12px; font-size: 14px; line-height: 1.6; max-width: 100%; overflow-wrap: break-word; }
.chat-msg.user .chat-bubble { background: #2080f0; color: #fff; }
.chat-msg.assistant .chat-bubble { background: #2a2a3e; color: #ddd; }
.chat-bubble.thinking { padding: 14px 20px; }
.dot { animation: blink 1.4s infinite; margin: 0 2px; color: #888; }
.dot:nth-child(2) { animation-delay: .2s; }
.dot:nth-child(3) { animation-delay: .4s; }
@keyframes blink { 0%,60%,100% { opacity: .2; } 30% { opacity: 1; } }
.chat-content :deep(b) { color: #fff; }
.tool-cards { margin-top: 8px; display: flex; flex-wrap: wrap; gap: 6px; }
.tool-card { display: flex; align-items: center; gap: 4px; padding: 4px 8px;
  background: #333; border-radius: 6px; font-size: 12px; }
.tool-icon { font-size: 12px; }
.tool-name { color: #aaa; }
.tool-status.running { color: #f0a020; }
.tool-status.done { color: #18a058; }
.tool-status.error { color: #d03050; }
.chat-input-area { display: flex; gap: 8px; padding: 12px; border-top: 1px solid #333; }
.chat-input-area :deep(.n-input) { flex: 1; }
</style>
