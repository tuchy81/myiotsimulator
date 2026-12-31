import { createRouter, createWebHistory } from 'vue-router'
import { useAuth } from './auth'

// 왼쪽 메뉴 (D1~D11). 조회는 모두 viewer부터 가능하고, 변경 버튼만 역할로 막는다.
export const MENU = [
  { path: '/install', no: 'D1', title: '설치 점검', component: () => import('./views/D1Install.vue') },
  { path: '/dashboard', no: 'D2', title: '대시보드', component: () => import('./views/D2Dashboard.vue') },
  { path: '/edges', no: 'D3', title: '엣지', component: () => import('./views/D3Edges.vue') },
  { path: '/onboarding', no: 'D4', title: '엣지 온보딩', component: () => import('./views/D4Onboarding.vue') },
  { path: '/broker', no: 'D5', title: '브로커', component: () => import('./views/D5Broker.vue') },
  { path: '/bridge', no: 'D6', title: '브리지', component: () => import('./views/D6Bridge.vue') },
  { path: '/certs', no: 'D7', title: '인증서', component: () => import('./views/D7Certs.vue') },
  { path: '/deploy', no: 'D8', title: '배포', component: () => import('./views/D8Deploy.vue') },
  { path: '/ext', no: 'D9', title: '예외 소스', component: () => import('./views/D9Ext.vue') },
  { path: '/alerts', no: 'D10', title: '경보·감사', component: () => import('./views/D10Alerts.vue') },
  { path: '/drivers', no: 'D11', title: '팩 카탈로그', component: () => import('./views/D11Drivers.vue') },
]

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: '/login', name: 'login', component: () => import('./views/Login.vue') },
    {
      path: '/',
      component: () => import('./components/MainLayout.vue'),
      redirect: '/dashboard',
      children: MENU.map((m) => ({ path: m.path, component: m.component, meta: { title: m.title } })),
    },
    { path: '/:pathMatch(.*)*', redirect: '/dashboard' },
  ],
})

router.beforeEach(async (to) => {
  const auth = useAuth()
  if (!auth.loaded) await auth.fetchMe()
  if (to.name === 'login') return auth.user ? { path: '/dashboard' } : true
  if (!auth.user) return { name: 'login', query: { redirect: to.fullPath } }
  return true
})
