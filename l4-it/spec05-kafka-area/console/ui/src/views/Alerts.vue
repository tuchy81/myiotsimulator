<script setup lang="ts">
// K10 경보·감사: 경보 목록, 변경 이력 / 경보 확인 처리
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, query } from '../api'
import { useAuth } from '../stores/auth'
import { fmtAgo, fmtTime, pretty, showError } from '../util'

const auth = useAuth()
const tab = ref('alerts')
const alerts = ref<any>({ alerts: [], rules: [], evaluatedAt: 0 })
const onlyFiring = ref(false)
const audit = ref<any[]>([])
const filter = reactive({ action: '', actor: '' })
let timer: number | undefined

async function loadAlerts() {
  try {
    alerts.value = await api.get('/alerts' + query({ state: onlyFiring.value ? 'FIRING' : '' }))
  } catch (e) {
    showError(e)
  }
}
async function loadAudit() {
  try {
    audit.value = await api.get('/audit' + query({ limit: 300, action: filter.action, actor: filter.actor }))
  } catch (e) {
    showError(e)
  }
}
async function ack(row: any) {
  try {
    await api.post(`/alerts/${row.id}/ack`)
    ElMessage.success('확인 처리했습니다')
    await loadAlerts()
  } catch (e) {
    showError(e)
  }
}
async function evaluate() {
  try {
    await api.post('/alerts/evaluate')
    await loadAlerts()
  } catch (e) {
    showError(e)
  }
}
const resultTag = (r: string) => ({ OK: 'success', FAILED: 'danger', DENIED: 'warning' } as Record<string, string>)[r] || 'info'
const resultLabel = (r: string) => ({ OK: '성공', FAILED: '실패', DENIED: '거부' } as Record<string, string>)[r] || r

onMounted(() => {
  loadAlerts()
  loadAudit()
  timer = window.setInterval(() => (tab.value === 'alerts' ? loadAlerts() : loadAudit()), 15000)
})
onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <h2 class="page-title">경보·감사 <span class="code">K10</span></h2>
  <el-tabs v-model="tab">
    <el-tab-pane label="경보" name="alerts">
      <div class="toolbar">
        <el-checkbox v-model="onlyFiring" @change="loadAlerts">발생 중인 것만</el-checkbox>
        <span class="hint">마지막 평가 {{ alerts.evaluatedAt ? fmtAgo(alerts.evaluatedAt) : '-' }} (30초마다)</span>
        <span class="spacer" />
        <el-button @click="loadAlerts">새로 고침</el-button>
        <el-button v-if="auth.can('operator')" @click="evaluate">지금 평가</el-button>
      </div>
      <div class="section">
        <el-table :data="alerts.alerts" size="small" empty-text="경보가 없습니다">
          <el-table-column label="상태" width="100"><template #default="{ row }"><el-tag :type="row.state === 'FIRING' ? 'danger' : 'info'" size="small">{{ row.state === 'FIRING' ? '발생 중' : '해소' }}</el-tag></template></el-table-column>
          <el-table-column label="등급" prop="severity" width="80" />
          <el-table-column label="규칙" prop="rule" width="170" />
          <el-table-column label="대상" prop="target" width="150" />
          <el-table-column label="내용" prop="message" min-width="320" />
          <el-table-column label="발생" width="165"><template #default="{ row }">{{ fmtTime(row.first_at) }}</template></el-table-column>
          <el-table-column label="해소" width="165"><template #default="{ row }">{{ fmtTime(row.resolved_at) }}</template></el-table-column>
          <el-table-column label="확인" width="190">
            <template #default="{ row }">
              <span v-if="row.acked_by">{{ row.acked_by }} · {{ fmtTime(row.acked_at) }}</span>
              <el-button v-else-if="auth.can('operator')" size="small" @click="ack(row)">확인 처리</el-button>
              <span v-else class="hint">미확인</span>
            </template>
          </el-table-column>
        </el-table>
      </div>
      <div class="section">
        <h3>경보 규칙 (스펙 05 §6.4)</h3>
        <el-table :data="alerts.rules" size="small">
          <el-table-column label="항목" prop="label" width="200" />
          <el-table-column label="조건" prop="condition" />
          <el-table-column label="규칙 ID" prop="rule" width="200" />
        </el-table>
      </div>
    </el-tab-pane>
    <el-tab-pane label="감사 기록" name="audit">
      <div class="toolbar">
        <el-input v-model="filter.action" placeholder="동작 (예: SITE_ONBOARD)" clearable style="width: 220px" @change="loadAudit" />
        <el-input v-model="filter.actor" placeholder="사용자" clearable style="width: 160px" @change="loadAudit" />
        <el-button @click="loadAudit">조회</el-button>
        <span class="hint">변경 동작과 내보내기, 거부된 변경 시도가 모두 남습니다. 운영 조작은 사유와 변경 전후 값이, 관리자 인증서를 연 것은 ADMIN_CREDENTIAL_USE 로 남습니다.</span>
      </div>
      <div class="section">
        <el-table :data="audit" size="small" empty-text="감사 기록이 없습니다">
          <el-table-column type="expand"><template #default="{ row }"><pre class="json" style="margin: 6px 48px">{{ pretty(row.detail ?? '(상세 없음)') }}</pre></template></el-table-column>
          <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
          <el-table-column label="사용자" prop="actor" width="120" />
          <el-table-column label="역할" prop="role" width="100" />
          <el-table-column label="동작" prop="action" width="190" />
          <el-table-column label="대상" prop="target" min-width="220" />
          <el-table-column label="사유" prop="reason" min-width="200" />
          <el-table-column label="결과" width="90"><template #default="{ row }"><el-tag :type="resultTag(row.result)" size="small">{{ resultLabel(row.result) }}</el-tag></template></el-table-column>
        </el-table>
      </div>
    </el-tab-pane>
  </el-tabs>
</template>
