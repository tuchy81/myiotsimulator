<script setup lang="ts">
import { onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api } from '../api'
import { ROLE_LABEL, useAuth } from '../auth'
import { MENU } from '../router'
import type { Overview } from '../types'

const auth = useAuth()
const route = useRoute()
const router = useRouter()

onMounted(async () => {
  try {
    auth.site = (await api.get<Overview>('/overview')).site
  } catch {
    /* 헤더의 사이트 표시는 실패해도 무시 */
  }
})

async function logout() {
  await auth.logout()
  router.replace({ name: 'login' })
}
</script>

<template>
  <el-container style="height: 100%">
    <el-aside width="190px" style="background: #111827">
      <div style="color: #fff; font-weight: 700; padding: 16px 20px; font-size: 16px">사이트 콘솔</div>
      <el-menu :default-active="route.path" router background-color="#111827" text-color="#d1d5db" active-text-color="#60a5fa" style="border-right: none">
        <el-menu-item v-for="m in MENU" :key="m.path" :index="m.path">
          <span class="mono" style="width: 34px; opacity: 0.6">{{ m.no }}</span>{{ m.title }}
        </el-menu-item>
      </el-menu>
    </el-aside>
    <el-container>
      <el-header height="48px" style="background: #fff; border-bottom: 1px solid #e5e7eb; display: flex; align-items: center; gap: 12px">
        <span>사이트 <b>{{ auth.site || '-' }}</b></span>
        <span style="flex: 1" />
        <span>{{ auth.user?.username }}</span>
        <el-tag v-if="auth.user" size="small" type="info">{{ ROLE_LABEL[auth.user.role] ?? auth.user.role }} ({{ auth.user.role }})</el-tag>
        <el-button size="small" @click="logout">로그아웃</el-button>
      </el-header>
      <el-main>
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>
