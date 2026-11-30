import { createRouter, createWebHashHistory } from 'vue-router'
import PlcList from './views/PlcList.vue'
import Tags from './views/Tags.vue'
import Faults from './views/Faults.vue'
import Commands from './views/Commands.vue'
import Scenarios from './views/Scenarios.vue'

// 스펙 01 §9 화면 5종
export default createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/plcs' },
    { path: '/plcs', component: PlcList, meta: { title: '설비 목록' } },
    { path: '/tags', component: Tags, meta: { title: '태그' } },
    { path: '/faults', component: Faults, meta: { title: '장애 주입' } },
    { path: '/commands', component: Commands, meta: { title: '명령 로그' } },
    { path: '/scenarios', component: Scenarios, meta: { title: '시나리오' } },
  ],
})
