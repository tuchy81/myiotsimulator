<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuth } from '../stores/auth'

const auth = useAuth()
const router = useRouter()
const route = useRoute()
const form = reactive({ username: '', password: '' })
const error = ref('')
const busy = ref(false)

async function submit() {
  error.value = ''
  busy.value = true
  try {
    await auth.login(form.username, form.password)
    router.push(typeof route.query.next === 'string' ? route.query.next : '/dashboard')
  } catch (e: any) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div style="height: 100%; display: flex; align-items: center; justify-content: center">
    <el-card style="width: 360px">
      <template #header><b>Kafka 콘솔 로그인</b></template>
      <el-form label-position="top" @submit.prevent="submit">
        <el-form-item label="사용자">
          <el-input v-model="form.username" autofocus autocomplete="username" />
        </el-form-item>
        <el-form-item label="비밀번호">
          <el-input v-model="form.password" type="password" show-password autocomplete="current-password" @keyup.enter="submit" />
        </el-form-item>
        <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom: 12px" />
        <el-button type="primary" :loading="busy" style="width: 100%" @click="submit">로그인</el-button>
      </el-form>
      <div class="hint" style="margin-top: 12px">
        개발 환경 계정: admin/admin (관리), operator/operator (운영), viewer/viewer (조회). 운영에서는 Keycloak OIDC 로 바꿉니다.
      </div>
    </el-card>
  </div>
</template>
