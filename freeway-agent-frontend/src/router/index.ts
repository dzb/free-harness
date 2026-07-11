import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
  {
    path: '/',
    name: 'Home',
    component: () => import('../views/HomeView.vue'),
    meta: { keepAlive: true, title: '首页' },
  },
  {
    path: '/diagnosis/:code',
    name: 'Diagnosis',
    component: () => import('../views/DiagnosisView.vue'),
    props: true,
    meta: { title: '诊断' },
  },
  {
    path: '/chat',
    name: 'Chat',
    component: () => import('../views/ChatView.vue'),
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
    meta: { title: '设置' },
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
  document.title = (to.meta.title as string) || 'Freeway Agent'
})

export default router
