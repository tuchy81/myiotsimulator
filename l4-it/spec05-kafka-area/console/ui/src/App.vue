<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuth } from './stores/auth'
import { screens } from './router'
import { api } from './api'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const area = ref<any>(null)
const firing = ref(0)

const visible = computed(() => screens.filter((s) => auth.can(s.minRole)))
const isLogin = computed(() => route.path === '/login')

async function loadArea() {
  if (!auth.loggedIn) return
  try {
    const o = await api.get('/overview')
    area.value = o.area
    firing.value = (o.alerts || []).length
  } catch {
    // 대시보드에서 오류를 보여준다
  }
}

async function logout() {
  await auth.logout()
  router.push('/login')
}

watch(() => auth.username, loadArea)
watch(
  () => route.query.denied,
  (d) => {
    if (d) ElMessage.warning(`'${d}' 화면을 볼 권한이 없습니다`)
  },
  { immediate: true },
)
onMounted(() => {
  loadArea()
  setInterval(loadArea, 30000)
})
</script>

<template>
  <router-view v-if="isLogin" />
  <el-container v-else style="height: 100%">
    <el-aside width="210px" style="background: #1f2d3d; color: #fff; display: flex; flex-direction: column">
      <div style="padding: 16px 18px 10px; font-size: 16px; font-weight: 600">
        Kafka 콘솔
        <div style="font-size: 12px; font-weight: 400; color: #a3b1c2; margin-top: 4px">
          사업부 {{ area?.division ?? '-' }} · 계약 {{ area?.contractVer ?? '-' }}
        </div>
      </div>
      <el-menu :default-active="route.path" router background-color="#1f2d3d" text-color="#cfd8e3" active-text-color="#fff" style="border-right: none; flex: 1">
        <el-menu-item v-for="s in visible" :key="s.path" :index="s.path">
          <span style="width: 34px; color: #7f8fa4; font-size: 11px">{{ s.code }}</span>
          <span>{{ s.title }}</span>
          <el-tag v-if="s.code === 'K10' && firing > 0" type="danger" effect="dark" size="small" round style="margin-left: 8px">{{ firing }}</el-tag>
        </el-menu-item>
      </el-menu>
      <div style="padding: 12px 18px; font-size: 12px; color: #a3b1c2; border-top: 1px solid #2f3f52">
        <div class="mono" style="word-break: break-all">{{ area?.bootstrap ?? '' }}</div>
        <div style="margin-top: 8px; display: flex; align-items: center; justify-content: space-between">
          <span>{{ auth.username }} ({{ auth.roleLabel }})</span>
          <el-button size="small" link style="color: #cfd8e3" @click="logout">로그아웃</el-button>
        </div>
      </div>
    </el-aside>
    <el-main style="padding: 18px 22px">
      <router-view :key="route.path" />
    </el-main>
  </el-container>
</template>
