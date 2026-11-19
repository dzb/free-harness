import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/HomeView.vue'),
    meta: { keepAlive: true, title: '首页' },
  },
  {
    path: '/chat',
    name: 'Chat',
    component: () => import('../views/ChatPage.vue'),
    meta: { title: '对话' },
  },
  {
    path: '/backtest',
    name: 'Backtest',
    component: () => import('../views/BacktestView.vue'),
    meta: { title: '回测' },
  },
  {
    path: '/batch',
    name: 'Batch',
    component: () => import('../views/BatchView.vue'),
    meta: { title: '批量' },
  },
  {
    path: '/sector',
    name: 'Sector',
    component: () => import('../views/SectorView.vue'),
    meta: { title: '板块' },
  },
  {
    path: '/settings',
    name: 'Settings',
    component: () => import('../views/SettingsView.vue'),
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
    meta: { title: 'Agent' },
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
