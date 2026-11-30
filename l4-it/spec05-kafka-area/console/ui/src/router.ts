import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuth } from './stores/auth'

// 화면 목록 (스펙 05 §6.2). minRole 은 표의 "최소 역할".
export const screens = [
  { path: '/install', code: 'K1', title: '설치 점검', minRole: 'admin', component: () => import('./views/Install.vue') },
  { path: '/dashboard', code: 'K2', title: '대시보드', minRole: 'viewer', component: () => import('./views/Dashboard.vue') },
  { path: '/catalog', code: 'K3', title: '토픽 카탈로그', minRole: 'admin', component: () => import('./views/Catalog.vue') },
  { path: '/sites', code: 'K4', title: '사이트 온보딩', minRole: 'operator', component: () => import('./views/Sites.vue') },
  { path: '/acls', code: 'K5', title: '계정·ACL', minRole: 'admin', component: () => import('./views/Acls.vue') },
  { path: '/groups', code: 'K6', title: '컨슈머 그룹', minRole: 'viewer', component: () => import('./views/Groups.vue') },
  { path: '/records', code: 'K7', title: '레코드 뷰어', minRole: 'operator', component: () => import('./views/Records.vue') },
  { path: '/dlq', code: 'K8', title: 'DLQ·미매핑', minRole: 'operator', component: () => import('./views/Dlq.vue') },
  { path: '/schemas', code: 'K9', title: '스키마', minRole: 'viewer', component: () => import('./views/Schemas.vue') },
  { path: '/alerts', code: 'K10', title: '경보·감사', minRole: 'viewer', component: () => import('./views/Alerts.vue') },
]

const routes: RouteRecordRaw[] = [
  { path: '/login', component: () => import('./views/Login.vue'), meta: { public: true } },
  { path: '/', redirect: '/dashboard' },
  ...screens.map((s) => ({ path: s.path, component: s.component, meta: { minRole: s.minRole, title: s.title, code: s.code } })),
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' },
]

export const router = createRouter({ history: createWebHistory(), routes })

router.beforeEach(async (to) => {
  const auth = useAuth()
  if (!auth.loaded) await auth.load()
  if (to.meta.public) return true
  if (!auth.loggedIn) return { path: '/login', query: { next: to.fullPath } }
  if (to.meta.minRole && !auth.can(to.meta.minRole as string)) return { path: '/dashboard', query: { denied: String(to.meta.title) } }
  return true
})
