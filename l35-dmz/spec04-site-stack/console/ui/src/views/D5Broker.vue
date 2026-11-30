<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { AclDenial, ApplyResult, BrokerClient, BrokerConfig, BrokerMetrics, Listener } from '../types'
import { act, confirm, fmtDuration, fmtNum, fmtTime, usePolling } from '../util'

const auth = useAuth()
const listeners = ref<Listener[]>([])
const metrics = ref<BrokerMetrics | null>(null)
const clients = ref<BrokerClient[]>([])
const denials = ref<AclDenial[]>([])
const config = ref<BrokerConfig | null>(null)
const limits = reactive({ edgeMessagesRate: '', edgeMaxConnRate: '', loaded: false })
const applyResult = ref<ApplyResult | null>(null)
const busy = ref('')

function setConfig(c: BrokerConfig, force = false) {
  config.value = c
  if (!limits.loaded || force) Object.assign(limits, { edgeMessagesRate: c.edgeMessagesRate, edgeMaxConnRate: c.edgeMaxConnRate, loaded: true })
}
const { error, refresh } = usePolling(async () => {
  const [l, m, c, d, cf] = await Promise.all([
    api.get<Listener[]>('/broker/listeners'),
    api.get<BrokerMetrics>('/broker/metrics'),
    api.get<BrokerClient[]>('/broker/clients'),
    api.get<AclDenial[]>('/broker/acl-denials'),
    api.get<BrokerConfig>('/broker/config'),
  ])
  listeners.value = l
  metrics.value = m
  clients.value = c
  denials.value = d
  setConfig(cf)
})

async function saveLimits() {
  if (!(await confirm('엣지 리스너 한도를 바꿉니다. 리스너에 바로 적용됩니다.'))) return
  busy.value = 'limits'
  const r = await act(() => api.put<BrokerConfig>('/broker/limits', { edgeMessagesRate: limits.edgeMessagesRate, edgeMaxConnRate: limits.edgeMaxConnRate }), '한도를 변경했습니다')
  busy.value = ''
  if (r) setConfig(r, true)
  refresh()
}
async function apply() {
  if (!(await confirm('브로커 설정(리스너, zone, ACL, 한도)을 다시 적용할까요?'))) return
  busy.value = 'apply'
  const r = await act(() => api.post<ApplyResult>('/broker/apply'), '설정을 재적용했습니다')
  busy.value = ''
  if (r) applyResult.value = r
  refresh()
}
</script>

<template>
  <PageHead title="D5 브로커" :error="error">
    <el-button type="primary" :disabled="!auth.can('admin')" :loading="busy === 'apply'" @click="apply">설정 재적용</el-button>
  </PageHead>

  <el-card v-if="applyResult" class="card" shadow="never">
    <template #header>
      <span class="card-title">재적용 결과</span> <StatusTag :status="applyResult.status" />
      <el-button link style="float: right" @click="applyResult = null">닫기</el-button>
    </template>
    <el-table :data="applyResult.checks ?? []" size="small">
      <el-table-column prop="name" label="항목" width="280" />
      <el-table-column label="결과" width="90"><template #default="{ row }"><StatusTag :status="row.status" /></template></el-table-column>
      <el-table-column prop="detail" label="상세" />
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">지표</span></template>
    <el-descriptions v-if="metrics" :column="4" size="small" border>
      <el-descriptions-item label="접속 수">{{ fmtNum(metrics.connections) }}</el-descriptions-item>
      <el-descriptions-item label="세션 수">{{ fmtNum(metrics.sessions) }}</el-descriptions-item>
      <el-descriptions-item label="수신 발행률">{{ fmtNum(metrics.receivedMsgRate) }} /s</el-descriptions-item>
      <el-descriptions-item label="송신 발행률">{{ fmtNum(metrics.sentMsgRate) }} /s</el-descriptions-item>
      <el-descriptions-item label="드롭률">{{ fmtNum(metrics.droppedMsgRate) }} /s</el-descriptions-item>
      <el-descriptions-item label="브리지 세션 큐">{{ fmtNum(metrics.bridgeQueueLen) }} / {{ fmtNum(metrics.bridgeQueueLimit) }}</el-descriptions-item>
      <el-descriptions-item label="브리지 큐 드롭">{{ fmtNum(metrics.bridgeQueueDropped) }}</el-descriptions-item>
      <el-descriptions-item label="인증 실패">{{ fmtNum(metrics.authFailures) }}</el-descriptions-item>
      <el-descriptions-item label="ACL 거부">{{ fmtNum(metrics.aclDenied) }}</el-descriptions-item>
      <el-descriptions-item label="속도 제한">{{ fmtNum(metrics.rateLimited) }}</el-descriptions-item>
      <el-descriptions-item label="가동 시간">{{ fmtDuration(metrics.uptimeSec) }}</el-descriptions-item>
      <el-descriptions-item label="버전">{{ metrics.version || '-' }}</el-descriptions-item>
    </el-descriptions>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">리스너</span></template>
    <el-table :data="listeners" size="small" border>
      <el-table-column prop="id" label="ID" width="140" />
      <el-table-column prop="name" label="이름" width="100" />
      <el-table-column prop="bind" label="바인드" width="150" />
      <el-table-column prop="zone" label="zone" width="90" />
      <el-table-column label="상태" width="90"><template #default="{ row }"><StatusTag :ok="row.running" yes="동작" no="중지" /></template></el-table-column>
      <el-table-column label="접속 / 최대" width="140"><template #default="{ row }">{{ row.connections }} / {{ row.maxConnections }}</template></el-table-column>
      <el-table-column prop="messagesRate" label="발행 한도" width="110" />
      <el-table-column prop="maxConnRate" label="접속 한도" width="110" />
      <el-table-column prop="mountpoint" label="mountpoint" />
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">클라이언트 ({{ clients.length }})</span></template>
    <el-table :data="clients" size="small" border max-height="360" empty-text="접속한 클라이언트가 없습니다">
      <el-table-column prop="clientId" label="clientId" min-width="170" show-overflow-tooltip />
      <el-table-column prop="username" label="사용자" min-width="130" show-overflow-tooltip />
      <el-table-column prop="listener" label="리스너" width="110" />
      <el-table-column prop="zone" label="zone" width="80" />
      <el-table-column prop="ip" label="IP" width="130" />
      <el-table-column label="접속 시각" width="170"><template #default="{ row }">{{ fmtTime(row.connectedAt) }}</template></el-table-column>
      <el-table-column prop="mqueueLen" label="세션 큐" width="80" />
      <el-table-column prop="mqueueDropped" label="큐 드롭" width="80" />
      <el-table-column prop="subscriptions" label="구독" width="70" />
      <el-table-column label="속성" min-width="160">
        <template #default="{ row }"><span class="mono">edge={{ row.attrs?.edge ?? '-' }} grp={{ row.attrs?.grp ?? '-' }}</span></template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">최근 ACL 거부</span></template>
    <el-table :data="denials" size="small" border max-height="300" empty-text="ACL 거부 없음">
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
      <el-table-column prop="clientId" label="clientId" min-width="160" show-overflow-tooltip />
      <el-table-column prop="username" label="사용자" width="140" show-overflow-tooltip />
      <el-table-column prop="action" label="동작" width="100" />
      <el-table-column prop="topic" label="토픽" min-width="260" show-overflow-tooltip />
    </el-table>
  </el-card>

  <el-row :gutter="12">
    <el-col :span="9">
      <el-card class="card" shadow="never">
        <template #header><span class="card-title">한도 변경</span></template>
        <el-form label-width="150px" size="small">
          <el-form-item label="엣지 발행 한도"><el-input v-model="limits.edgeMessagesRate" placeholder="2000/s" :disabled="!auth.can('admin')" /></el-form-item>
          <el-form-item label="엣지 접속 한도"><el-input v-model="limits.edgeMaxConnRate" placeholder="10/s" :disabled="!auth.can('admin')" /></el-form-item>
          <el-form-item label="ext 발행 한도">{{ config?.extMessagesRate ?? '-' }}</el-form-item>
          <el-form-item label="브리지 세션 큐 길이">{{ fmtNum(config?.bridgeQueueLen) }}</el-form-item>
          <el-form-item label="마지막 적용">{{ fmtTime(config?.lastAppliedAt) }} {{ config?.lastAppliedBy ?? '' }}</el-form-item>
          <el-form-item>
            <el-button type="primary" :disabled="!auth.can('admin')" :loading="busy === 'limits'" @click="saveLimits">한도 변경</el-button>
          </el-form-item>
        </el-form>
      </el-card>
    </el-col>
    <el-col :span="15">
      <el-card class="card" shadow="never">
        <template #header><span class="card-title">적용된 ACL (acl.conf, 사이트 {{ config?.site ?? '-' }})</span></template>
        <pre class="pre">{{ config?.acl || '(없음)' }}</pre>
      </el-card>
    </el-col>
  </el-row>
</template>
