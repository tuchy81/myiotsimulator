<script setup lang="ts">
import { ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { BridgeEvent, BridgeStatus } from '../types'
import { confirm, errMsg, fmtDuration, fmtNum, fmtTime, usePolling } from '../util'

const auth = useAuth()
const st = ref<BridgeStatus | null>(null)
const events = ref<BridgeEvent[]>([])
const busy = ref(false)

const { error, refresh } = usePolling(async () => {
  const [s, e] = await Promise.all([api.get<BridgeStatus>('/bridge/status'), api.get<BridgeEvent[]>('/bridge/events?type=REBIRTH')])
  st.value = s
  events.value = e
})

async function failover() {
  if (!(await confirm('브리지 액티브 전환을 실행할까요?'))) return
  busy.value = true
  let ok = false
  let message = ''
  try {
    const r = await api.post<{ ok: boolean; message?: string }>('/bridge/failover')
    ok = !!r?.ok
    message = r?.message || (ok ? '전환을 요청했습니다' : '전환하지 못했습니다')
  } catch (e) {
    message = errMsg(e)
  }
  busy.value = false
  ElMessageBox.alert(message, '액티브 전환', { type: ok ? 'success' : 'warning', confirmButtonText: '닫기' }).catch(() => undefined)
  refresh()
}
</script>

<template>
  <PageHead title="D6 브리지" :error="error">
    <el-button type="primary" :disabled="!auth.can('admin')" :loading="busy" @click="failover">액티브 전환</el-button>
  </PageHead>

  <el-alert v-if="st && !st.reachable" type="error" :closable="false" show-icon class="card" :title="'브리지에 연결할 수 없습니다: ' + (st.message ?? '')" />

  <template v-if="st?.reachable">
    <el-card class="card" shadow="never">
      <template #header><span class="card-title">상태</span></template>
      <el-descriptions :column="3" size="small" border>
        <el-descriptions-item label="브리지 ID">{{ st.bridgeId }}</el-descriptions-item>
        <el-descriptions-item label="역할"><el-tag size="small">{{ st.role }}</el-tag></el-descriptions-item>
        <el-descriptions-item label="단계">{{ st.phase }}</el-descriptions-item>
        <el-descriptions-item label="STATE">
          <StatusTag :ok="st.state?.online ?? null" yes="온라인" no="오프라인" />
          <span v-if="st.state?.reason" class="muted"> {{ st.state.reason }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="STATE 시각">{{ fmtTime(st.state?.timestamp) }}</el-descriptions-item>
        <el-descriptions-item label="STATE 마지막 발행">{{ fmtTime(st.state?.lastPublishedAt) }}</el-descriptions-item>
        <el-descriptions-item label="MQTT"><StatusTag :ok="st.mqtt?.connected ?? null" yes="연결됨" no="끊김" /> <span class="mono">{{ st.mqtt?.url }}</span></el-descriptions-item>
        <el-descriptions-item label="MQTT 접속 시각">{{ fmtTime(st.mqtt?.connectedAt) }}</el-descriptions-item>
        <el-descriptions-item label="온라인 엣지">{{ st.edgesOnline ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="Kafka"><StatusTag :ok="st.kafka?.connected ?? null" yes="연결됨" no="끊김" /> <span class="mono">{{ st.kafka?.bootstrap }}</span></el-descriptions-item>
        <el-descriptions-item label="Kafka 인증">{{ st.kafka?.auth ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="Kafka 지연">{{ st.kafka?.lastProduceLatencyMs ?? '-' }} ms</el-descriptions-item>
        <el-descriptions-item label="Kafka 대기 큐">{{ fmtNum(st.kafka?.queueSize) }}</el-descriptions-item>
        <el-descriptions-item label="Kafka 전송 / 드롭">{{ fmtNum(st.kafka?.produced) }} / {{ fmtNum(st.kafka?.dropped) }}</el-descriptions-item>
        <el-descriptions-item label="가동 시간">{{ fmtDuration(st.uptimeSec) }}</el-descriptions-item>
        <el-descriptions-item label="처리율 (MQTT 수신)">{{ fmtNum(st.rates?.mqttPerSec) }} /s</el-descriptions-item>
        <el-descriptions-item label="처리율 (Kafka 전송)">{{ fmtNum(st.rates?.kafkaPerSec) }} /s</el-descriptions-item>
        <el-descriptions-item label="Kafka 마지막 오류">{{ st.kafka?.lastError || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">경로</span></template>
      <el-table :data="st.routes ?? []" size="small" border>
        <el-table-column prop="key" label="종류" width="110" />
        <el-table-column prop="input" label="입력 (MQTT)" min-width="240" show-overflow-tooltip />
        <el-table-column prop="output" label="출력 (Kafka)" min-width="180" show-overflow-tooltip />
        <el-table-column prop="total" label="누계" width="100" />
        <el-table-column prop="lastMinute" label="최근 1분" width="100" />
        <el-table-column label="실패" width="90">
          <template #default="{ row }"><span :style="row.failed > 0 ? 'color:#dc2626;font-weight:600' : ''">{{ row.failed }}</span></template>
        </el-table-column>
      </el-table>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">다운링크 (명령)</span></template>
      <el-descriptions :column="3" size="small" border>
        <el-descriptions-item label="동작"><StatusTag :ok="st.downlink?.running ?? null" yes="동작" no="중지" /></el-descriptions-item>
        <el-descriptions-item label="컨슈머 그룹">{{ st.downlink?.consumerGroup ?? '-' }}</el-descriptions-item>
        <el-descriptions-item label="발행">{{ fmtNum(st.downlink?.published) }}</el-descriptions-item>
        <el-descriptions-item label="타 사이트 폐기">{{ fmtNum(st.downlink?.droppedForeign) }}</el-descriptions-item>
        <el-descriptions-item label="오류">{{ fmtNum(st.downlink?.errors) }}</el-descriptions-item>
        <el-descriptions-item label="마지막 오류">{{ st.downlink?.lastError || '-' }}</el-descriptions-item>
      </el-descriptions>
    </el-card>
  </template>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">Rebirth 이력</span></template>
    <el-table :data="events" size="small" border max-height="360" empty-text="Rebirth 이력 없음">
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
      <el-table-column prop="type" label="유형" width="110" />
      <el-table-column prop="edgeNodeId" label="엣지" width="180" />
      <el-table-column prop="message" label="내용" />
    </el-table>
  </el-card>
</template>
