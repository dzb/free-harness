<template>
  <div class="notif-stack" v-if="notifications.length">
    <div
      v-for="(n, i) in notifications.slice(0, 3)"
      :key="i"
      class="notif-item"
      :class="{
        'notif-warn': n.type.includes('failed') || n.type.includes('alert'),
        'notif-ok': n.type.includes('done')
      }"
    >
      {{ n.message }}
    </div>
  </div>
</template>

<script setup lang="ts">
interface Notification {
  type: string
  message: string
}

interface Props {
  notifications: Notification[]
}

defineProps<Props>()
</script>

<style scoped>
.notif-stack {
  position: fixed;
  top: 60px;
  right: 16px;
  z-index: 1000;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: 320px;
}

.notif-item {
  padding: 10px 14px;
  background: rgba(255, 255, 255, 0.95);
  border: 1px solid #e0e0e0;
  border-radius: 6px;
  font-size: 13px;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.1);
  animation: slideIn 0.3s ease-out;
}

.notif-warn {
  border-left: 3px solid #f0a020;
  background: rgba(240, 160, 32, 0.05);
}

.notif-ok {
  border-left: 3px solid #18a058;
  background: rgba(24, 160, 88, 0.05);
}

@keyframes slideIn {
  from {
    transform: translateX(100%);
    opacity: 0;
  }
  to {
    transform: translateX(0);
    opacity: 1;
  }
}
</style>
