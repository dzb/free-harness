import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/HomeView.vue'),
    meta: { keepAlive: true, title: '首页', icon: '🏠' },
  },
  {
    path: '/chat',
    name: 'Chat',
    component: () => import('../views/ChatPage.vue'),
    meta: { title: '对话', icon: '💬' },
  },
  {
    path: '/backtest',
    name: 'Backtest',
    component: () => import('../views/BacktestView.vue'),
    meta: { title: '回测', icon: '📈' },
  },
  {
    path: '/batch',
    name: 'Batch',
    component: () => import('../views/BatchView.vue'),
    meta: { title: '批量', icon: '📋' },
  },
  {
    path: '/sector',
    name: 'Sector',
    component: () => import('../views/SectorView.vue'),
    meta: { title: '板块', icon: '🧭' },
  },
  {
    path: '/settings',
    name: 'Settings',
    component: () => import('../views/SettingsView.vue'),
    meta: { title: '设置', icon: '⚙️' },
  },
  {
    path: '/setup',
    name: 'Setup',
    component: () => import('../views/SetupView.vue'),
    meta: { title: '首次启动准备' },
  }, {
    path: '/agent',
    name: 'Agent',
    component: () => import('../views/AgentView.vue'),
    meta: { title: 'Agent', icon: '🤖' },
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes,
  scrollBehavior() {
    return { top: 0 }
  },
})

router.afterEach((to) => {
  document.title = (to.meta.title as string) || 'Freeway Harness'
})

export default router
