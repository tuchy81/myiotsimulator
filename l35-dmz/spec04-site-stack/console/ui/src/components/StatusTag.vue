<script setup lang="ts">
// 상태 문자열(PASS/WARN/FAIL/UP/DOWN/…) 또는 참·거짓(ok)을 색 태그로 보여준다.
import { computed } from 'vue'

const props = defineProps<{ status?: string | null; ok?: boolean | null; yes?: string; no?: string }>()

const GOOD = ['PASS', 'UP', 'OK', 'ACTIVE', 'ENROLLED', 'LIVE', 'RUNNING_OK', 'ONLINE']
const WARN = ['WARN', 'USED', 'EXPIRING', 'EXPIRED', 'REPLAY', 'REPLAYING', 'DEGRADED', 'STANDBY']
const BAD = ['FAIL', 'DOWN', 'ERROR', 'CRIT', 'DENIED', 'BANNED', 'REVOKED', 'DISABLED', 'OFFLINE', 'CONFIG_INVALID']
const LABEL: Record<string, string> = { PASS: '통과', WARN: '경고', FAIL: '실패', PENDING: '대기', RUNNING: '실행 중', EXPIRING: '만료 임박' }

const view = computed(() => {
  if (props.status === undefined) {
    if (props.ok === null || props.ok === undefined) return { type: 'info' as const, text: '-' }
    return props.ok
      ? { type: 'success' as const, text: props.yes ?? '정상' }
      : { type: 'danger' as const, text: props.no ?? '이상' }
  }
  const s = (props.status ?? '').toString()
  const u = s.toUpperCase()
  const type = GOOD.includes(u) ? 'success' : WARN.includes(u) ? 'warning' : BAD.includes(u) ? 'danger' : u === 'RUNNING' ? 'primary' : 'info'
  return { type: type as 'success' | 'warning' | 'danger' | 'primary' | 'info', text: LABEL[u] ?? (s || '-') }
})
</script>

<template>
  <el-tag :type="view.type" size="small" disable-transitions>{{ view.text }}</el-tag>
</template>
