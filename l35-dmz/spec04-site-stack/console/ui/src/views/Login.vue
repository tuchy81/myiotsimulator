<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuth } from '../auth'
import { errMsg } from '../util'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const form = reactive({ username: '', password: '' })
const error = ref('')
const busy = ref(false)

async function submit() {
  if (!form.username || !form.password) return
  busy.value = true
  error.value = ''
  try {
    await auth.login(form.username, form.password)
    const r = typeof route.query.redirect === 'string' && route.query.redirect.startsWith('/') ? route.query.redirect : '/dashboard'
    router.replace(r)
  } catch (e) {
    error.value = errMsg(e)
  } finally {
    busy.value = false
  }
}
function fill(u: string) {
  form.username = u
  form.password = u
}
</script>

<template>
  <div style="height: 100%; display: flex; align-items: center; justify-content: center">
    <el-card style="width: 360px">
      <template #header><b>사이트 콘솔 로그인</b></template>
      <el-form label-position="top" @submit.prevent="submit">
        <el-form-item label="사용자">
          <el-input v-model="form.username" autocomplete="username" autofocus />
        </el-form-item>
        <el-form-item label="비밀번호">
          <el-input v-model="form.password" type="password" autocomplete="current-password" show-password @keyup.enter="submit" />
        </el-form-item>
        <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon style="margin-bottom: 12px" />
        <el-button type="primary" native-type="submit" :loading="busy" style="width: 100%">로그인</el-button>
      </el-form>
      <div class="muted" style="margin-top: 14px">
        개발용 계정 (비밀번호는 계정 이름과 같음):
        <el-link type="primary" @click="fill('admin')">admin</el-link> ·
        <el-link type="primary" @click="fill('operator')">operator</el-link> ·
        <el-link type="primary" @click="fill('viewer')">viewer</el-link>
      </div>
    </el-card>
  </div>
</template>
