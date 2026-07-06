<template>
  <span class="hdr-health" v-if="healthTopics.length">
    <span
      v-for="t in healthTopics"
      :key="t.topic"
      class="health-dot"
      :class="{ ok: t.ok, fail: !t.ok }"
      :title="topicLabel(t.topic) + (t.ok ? ' ✓' : ' ✗')"
    />
  </span>
</template>

<script setup lang="ts">
interface HealthTopic {
  topic: string
  ok: boolean
}

interface Props {
  healthTopics: HealthTopic[]
}

defineProps<Props>()

const topicLabel = (topic: string): string => {
  const labels: Record<string, string> = {
    'quote': '行情',
    'fundamentals': '基本面',
    'news': '新闻',
    'kline': 'K线',
    'fundflow': '资金流',
    'sentiment': '情绪'
  }
  return labels[topic] || topic
}
</script>

<style scoped>
.hdr-health {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: 8px;
}

.health-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background-color: #d0d0d0;
}

.health-dot.ok {
  background-color: #18a058;
}

.health-dot.fail {
  background-color: #d03050;
}
</style>
