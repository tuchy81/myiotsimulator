<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { api, qs } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { Alert, AuditRow } from '../types'
import { act, fmtTime, usePolling } from '../util'

const auth = useAuth()
const tab = ref('alerts')
const openOnly = ref(true)
const alerts = ref<Alert[]>([])
const audit = ref<AuditRow[]>([])
const filter = reactive({ actor: '', action: '', limit: 200 })

const { error, refresh } = usePolling(async () => {
  if (tab.value === 'alerts') alerts.value = await api.get<Alert[]>('/alerts' + qs({ open: openOnly.value }))
  else audit.value = await api.get<AuditRow[]>('/audit' + qs({ limit: filter.limit, actor: filter.actor.trim(), action: filter.action.trim() }))
})
watch([tab, openOnly], () => refresh())

async function ack(a: Alert) {
  await act(() => api.post<Alert>(`/alerts/${encodeURIComponent(String(a.id))}/ack`), '확인 처리했습니다')
  refresh()
}
</script>

<template>
  <PageHead title="D10 경보·감사" :error="error" />
  <el-card shadow="never">
    <el-tabs v-model="tab">
      <el-tab-pane label="경보" name="alerts">
        <div class="toolbar">
          <el-radio-group v-model="openOnly" size="small">
            <el-radio-button :value="true">열린 경보</el-radio-button>
            <el-radio-button :value="false">확인된 경보</el-radio-button>
          </el-radio-group>
        </div>
        <el-table :data="alerts" size="small" border empty-text="경보가 없습니다">
          <el-table-column label="최근 발생" width="170"><template #default="{ row }">{{ fmtTime(row.lastTs ?? row.ts) }}</template></el-table-column>
          <el-table-column label="최초 발생" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
          <el-table-column label="심각도" width="90"><template #default="{ row }"><StatusTag :status="row.severity" /></template></el-table-column>
          <el-table-column prop="kind" label="종류" width="160" />
          <el-table-column prop="source" label="출처" width="170" show-overflow-tooltip />
          <el-table-column prop="message" label="내용" min-width="240" />
          <el-table-column prop="count" label="횟수" width="70" />
          <el-table-column label="확인" width="190">
            <template #default="{ row }">
              <span v-if="row.ackedAt">{{ row.ackedBy }} · {{ fmtTime(row.ackedAt) }}</span>
              <el-button v-else size="small" :disabled="!auth.can('operator')" @click="ack(row)">확인 처리</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="감사 기록" name="audit">
        <div class="toolbar">
          <el-input v-model="filter.actor" size="small" placeholder="수행자" clearable style="width: 160px" @keyup.enter="refresh" @clear="refresh" />
          <el-input v-model="filter.action" size="small" placeholder="동작" clearable style="width: 200px" @keyup.enter="refresh" @clear="refresh" />
          <el-select v-model="filter.limit" size="small" style="width: 110px" @change="refresh">
            <el-option v-for="n in [100, 200, 500, 1000]" :key="n" :label="`${n}건`" :value="n" />
          </el-select>
          <el-button size="small" type="primary" @click="refresh">조회</el-button>
        </div>
        <el-table :data="audit" size="small" border empty-text="감사 기록이 없습니다">
          <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
          <el-table-column prop="actor" label="수행자" width="110" />
          <el-table-column prop="role" label="역할" width="90" />
          <el-table-column prop="action" label="동작" width="200" show-overflow-tooltip />
          <el-table-column prop="target" label="대상" width="200" show-overflow-tooltip />
          <el-table-column prop="detail" label="상세" min-width="240" show-overflow-tooltip />
          <el-table-column label="결과" width="80"><template #default="{ row }"><StatusTag :status="row.result" /></template></el-table-column>
        </el-table>
      </el-tab-pane>
    </el-tabs>
  </el-card>
</template>
