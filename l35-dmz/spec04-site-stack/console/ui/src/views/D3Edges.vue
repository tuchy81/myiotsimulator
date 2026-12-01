<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import Sparkline from '../components/Sparkline.vue'
import StatusTag from '../components/StatusTag.vue'
import type { EdgeDetail, EdgeRow, TraceView } from '../types'
import { act, confirm, fmtNum, fmtTime, shortDigest, usePolling } from '../util'

const auth = useAuth()
const edges = ref<EdgeRow[]>([])
const selected = ref('')
const detail = ref<EdgeDetail | null>(null)
const open = ref(false)
const trace = ref<TraceView | null>(null)
const KAFKA_LABEL: Record<string, string> = { OK: '기록됨', PENDING: '대기', DROPPED: '버려짐', NONE: '보낼 것 없음', IGNORED: '중계 안 함' }

async function loadDetail() {
  if (!open.value || !selected.value) return
  const d = await api.get<EdgeDetail>(`/edges/${encodeURIComponent(selected.value)}`)
  if (d.edgeNodeId === selected.value) detail.value = d
  const t = await api.get<TraceView>(`/edges/${encodeURIComponent(selected.value)}/trace`).catch(() => null)
  if (t && t.edgeNodeId === selected.value) trace.value = t
}
const { error, refresh } = usePolling(async () => {
  edges.value = await api.get<EdgeRow[]>('/edges')
  await loadDetail()
})

function show(row: EdgeRow) {
  selected.value = row.edgeNodeId
  detail.value = null
  trace.value = null
  open.value = true
  refresh()
}
watch(open, (v) => {
  if (!v) detail.value = null
})

async function rebirth(edge: string) {
  if (!(await confirm(`${edge}에 Rebirth를 요청할까요?`))) return
  const r = await act(() => api.post<{ requested: boolean; message?: string }>(`/edges/${encodeURIComponent(edge)}/rebirth`))
  if (r) (r.requested ? ElMessage.success : ElMessage.warning)(r.message || (r.requested ? 'Rebirth를 요청했습니다' : '요청하지 못했습니다'))
  refresh()
}
// 메시지 흐름 추적 (스펙 04 §8.2.2): 머리 정보만, 30분 뒤 자동 중지, 동시에 5대까지
async function traceStart(edge: string) {
  const r = await act(() => api.post<TraceView>(`/edges/${encodeURIComponent(edge)}/trace`), '추적을 시작했습니다 (30분 뒤 자동 중지)')
  if (r) trace.value = r
  refresh()
}
async function traceStop(edge: string) {
  await act(() => api.del(`/edges/${encodeURIComponent(edge)}/trace`), '추적을 중지했습니다')
  refresh()
}
async function disconnect(edge: string) {
  if (!(await confirm(`${edge}의 브로커 접속을 끊을까요? 엣지는 곧 다시 접속합니다.`))) return
  await act(() => api.post(`/edges/${encodeURIComponent(edge)}/disconnect`), '접속을 끊었습니다')
  refresh()
}

const TREND = [
  { key: 'cpu_pct', label: 'CPU %', max: 100 },
  { key: 'mem_pct', label: '메모리 %', max: 100 },
  { key: 'disk_pct', label: '디스크 %', max: 100 },
  { key: 'buffer_bytes', label: '버퍼(bytes)', max: undefined },
]
const trend = computed(() =>
  TREND.map((t) => {
    const values = (detail.value?.healthTrend ?? []).map((p) => Number(p.metrics?.[t.key])).filter((v) => !Number.isNaN(v))
    return { ...t, values, last: values.length ? values[values.length - 1] : null }
  }),
)
const healthRows = computed(() => Object.entries(detail.value?.health?.metrics ?? {}).map(([name, value]) => ({ name, value })))
</script>

<template>
  <PageHead title="D3 엣지" :error="error" />
  <el-card shadow="never">
    <el-table :data="edges" size="small" border empty-text="등록된 엣지가 없습니다">
      <el-table-column label="엣지" min-width="160">
        <template #default="{ row }"><el-link type="primary" @click="show(row)">{{ row.edgeNodeId }}</el-link></template>
      </el-table-column>
      <el-table-column label="온라인" width="90">
        <template #default="{ row }"><StatusTag :ok="row.online" yes="온라인" no="오프라인" /></template>
      </el-table-column>
      <el-table-column label="마지막 BIRTH" width="170">
        <template #default="{ row }">{{ fmtTime(row.lastBirthTs) }}</template>
      </el-table-column>
      <el-table-column prop="seqErrors" label="seq 오류" width="90" />
      <el-table-column label="저널 상태" width="110">
        <template #default="{ row }"><StatusTag :status="row.journalState" /></template>
      </el-table-column>
      <el-table-column label="인증서 잔여" width="110">
        <template #default="{ row }">
          <span v-if="row.certDaysLeft === null || row.certDaysLeft === undefined">-</span>
          <el-tag v-else size="small" :type="row.certDaysLeft < 30 ? 'danger' : 'success'">{{ row.certDaysLeft }}일</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="배포 리비전" min-width="170">
        <template #default="{ row }"><span class="mono" :title="row.deployRev">{{ shortDigest(row.deployRev) }}</span></template>
      </el-table-column>
      <el-table-column prop="deviceCount" label="장치" width="70" />
      <el-table-column prop="ring" label="링" width="90" />
      <el-table-column label="동작" width="190">
        <template #default="{ row }">
          <div class="actions">
            <el-button size="small" :disabled="!auth.can('operator')" @click="rebirth(row.edgeNodeId)">Rebirth</el-button>
            <el-button size="small" type="danger" plain :disabled="!auth.can('operator')" @click="disconnect(row.edgeNodeId)">접속 끊기</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-drawer v-model="open" :title="`엣지 상세 — ${selected}`" size="720px">
    <div v-if="detail">
      <div class="toolbar">
        <el-button size="small" :disabled="!auth.can('operator')" @click="rebirth(detail.edgeNodeId)">Rebirth 요청</el-button>
        <el-button size="small" type="danger" plain :disabled="!auth.can('operator')" @click="disconnect(detail.edgeNodeId)">접속 끊기</el-button>
      </div>
      <el-descriptions :column="2" size="small" border class="card">
        <el-descriptions-item label="온라인"><StatusTag :ok="detail.online" yes="온라인" no="오프라인" /></el-descriptions-item>
        <el-descriptions-item label="등록 상태"><StatusTag :status="detail.status" /></el-descriptions-item>
        <el-descriptions-item label="링">{{ detail.ring }}</el-descriptions-item>
        <el-descriptions-item label="담당 조직">{{ detail.org || '-' }}</el-descriptions-item>
        <el-descriptions-item label="마지막 BIRTH">{{ fmtTime(detail.lastBirthTs) }}</el-descriptions-item>
        <el-descriptions-item label="마지막 수신">{{ fmtTime(detail.lastSeenTs) }}</el-descriptions-item>
        <el-descriptions-item label="seq 오류">{{ detail.seqErrors }}</el-descriptions-item>
        <el-descriptions-item label="저널 상태"><StatusTag :status="detail.journalState" /></el-descriptions-item>
        <el-descriptions-item label="인증서 잔여">{{ detail.certDaysLeft ?? '-' }}일 ({{ fmtTime(detail.certNotAfter) }})</el-descriptions-item>
        <el-descriptions-item label="배포 리비전"><span class="mono">{{ detail.deployRev || '-' }}</span></el-descriptions-item>
        <el-descriptions-item label="게시된 설정" :span="2"><span class="mono">{{ detail.publishedDigest || '-' }}</span></el-descriptions-item>
      </el-descriptions>

      <h4>헬스 추세</h4>
      <el-row :gutter="8" class="card">
        <el-col v-for="t in trend" :key="t.key" :span="12" style="margin-bottom: 8px">
          <div class="muted">{{ t.label }} · 현재 {{ fmtNum(t.last) }}</div>
          <Sparkline :values="t.values" :max="t.max" :width="320" :height="36" />
        </el-col>
      </el-row>

      <h4>
        최근 메시지 흐름
        <el-tag size="small" :type="trace?.active ? 'success' : 'info'" style="margin-left: 6px">{{ trace?.active ? '추적 중' : '꺼짐' }}</el-tag>
        <span v-if="trace?.active" class="muted" style="margin-left: 6px">{{ fmtTime(trace.expiresAt) }}에 자동 중지 · {{ trace.count }}/{{ trace.ringSize }}건</span>
        <span style="float: right">
          <el-button v-if="!trace?.active" size="small" :disabled="!auth.can('operator')" @click="traceStart(detail.edgeNodeId)">추적 시작</el-button>
          <el-button v-else size="small" type="warning" plain :disabled="!auth.can('operator')" @click="traceStop(detail.edgeNodeId)">추적 중지</el-button>
        </span>
      </h4>
      <div class="muted" style="margin-bottom: 6px">
        브리지가 받은 메시지의 머리 정보만 보여 줍니다(메트릭 이름·값, 명령 봉투 내용은 모으지 않습니다). 동시에 {{ trace?.maxEdges ?? 5 }}대까지
        <span v-if="trace?.tracing?.length"> · 추적 중: {{ trace.tracing.join(', ') }}</span>
      </div>
      <el-table :data="trace?.entries ?? []" size="small" border class="card" max-height="280" :empty-text="trace?.active ? '아직 받은 메시지가 없습니다' : '추적이 꺼져 있습니다'">
        <el-table-column label="수신 시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
        <el-table-column prop="msgType" label="타입" width="110" />
        <el-table-column label="장치" min-width="90"><template #default="{ row }">{{ row.deviceId ?? '-' }}</template></el-table-column>
        <el-table-column label="seq" width="60"><template #default="{ row }">{{ row.seq ?? '-' }}</template></el-table-column>
        <el-table-column prop="size" label="크기(B)" width="80" />
        <el-table-column label="재전송" width="70"><template #default="{ row }">{{ row.isHistorical === null ? '-' : row.isHistorical ? '예' : '' }}</template></el-table-column>
        <el-table-column label="Kafka" width="110">
          <template #default="{ row }">{{ KAFKA_LABEL[row.kafka] ?? row.kafka }}{{ row.kafkaLatencyMs !== null ? ` ${row.kafkaLatencyMs}ms` : '' }}</template>
        </el-table-column>
      </el-table>

      <h4>장치</h4>
      <el-table :data="detail.devices ?? []" size="small" border class="card" empty-text="장치 없음">
        <el-table-column prop="deviceId" label="장치" />
        <el-table-column label="온라인" width="90">
          <template #default="{ row }"><StatusTag :ok="row.online" yes="온라인" no="오프라인" /></template>
        </el-table-column>
        <el-table-column label="BIRTH" width="170"><template #default="{ row }">{{ fmtTime(row.birthTs) }}</template></el-table-column>
        <el-table-column label="마지막 수신" width="170"><template #default="{ row }">{{ fmtTime(row.lastSeenTs) }}</template></el-table-column>
      </el-table>

      <h4>헬스 지표 <span class="muted">({{ fmtTime(detail.health?.ts) }})</span></h4>
      <el-table :data="healthRows" size="small" border class="card" max-height="260" empty-text="헬스 정보 없음">
        <el-table-column prop="name" label="지표" />
        <el-table-column prop="value" label="값" />
      </el-table>

      <h4>수명주기 이력</h4>
      <el-table :data="detail.lifecycle ?? []" size="small" border class="card" max-height="260" empty-text="이력 없음">
        <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
        <el-table-column prop="type" label="유형" width="110" />
        <el-table-column prop="deviceId" label="장치" />
        <el-table-column prop="bdSeq" label="bdSeq" width="80" />
      </el-table>

      <h4>인증서</h4>
      <el-table :data="detail.certs ?? []" size="small" border empty-text="인증서 없음">
        <el-table-column prop="serial" label="일련번호" min-width="160" show-overflow-tooltip />
        <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.notAfter) }}</template></el-table-column>
        <el-table-column label="잔여" width="80"><template #default="{ row }">{{ row.daysLeft }}일</template></el-table-column>
        <el-table-column label="상태" width="90">
          <template #default="{ row }"><StatusTag :status="row.revokedAt ? 'REVOKED' : 'ACTIVE'" /></template>
        </el-table-column>
      </el-table>
    </div>
    <div v-else v-loading="true" style="height: 200px" />
  </el-drawer>
</template>
