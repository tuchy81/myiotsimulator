<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type {
  AclDenial, ApplyResult, BrokerClient, BrokerConfig, BrokerMetrics, DriftItem, DriftView, License, Listener, PurgeResult, RetainedMessage,
  RetainedView, RevertResult,
} from '../types'
import { ElMessage } from 'element-plus'
import { qs } from '../api'
import { act, askReason, confirm, fmtDuration, fmtNum, fmtTime, usePolling } from '../util'

const auth = useAuth()
const listeners = ref<Listener[]>([])
const metrics = ref<BrokerMetrics | null>(null)
const clients = ref<BrokerClient[]>([])
const denials = ref<AclDenial[]>([])
const config = ref<BrokerConfig | null>(null)
const limits = reactive({ edgeMessagesRate: '', edgeMaxConnRate: '', extMessagesRate: '', bridgeQueueLen: '', loaded: false })
const drift = ref<DriftView | null>(null)
const retained = ref<RetainedView | null>(null)
const license = ref<License | null>(null)
const site = ref('')

const KIND_LABEL: Record<string, string> = { VALUE: '값이 다름', EXTRA: '원본에 없는 항목', MISSING: '실제에 없는 항목' }
const ACTION_LABEL: Record<string, string> = { REVERT: '원본으로 되돌리기', DELETE: '삭제', REAPPLY: '재적용' }
const applyResult = ref<ApplyResult | null>(null)
const busy = ref('')

function setConfig(c: BrokerConfig, force = false) {
  config.value = c
  site.value = c.site
  if (!limits.loaded || force) {
    Object.assign(limits, {
      edgeMessagesRate: c.edgeMessagesRate, edgeMaxConnRate: c.edgeMaxConnRate, extMessagesRate: c.extMessagesRate,
      bridgeQueueLen: String(c.bridgeQueueLen ?? ''), loaded: true,
    })
  }
}
const { error, refresh } = usePolling(async () => {
  const [l, m, c, d, cf, df, rt, lc] = await Promise.all([
    api.get<Listener[]>('/broker/listeners'),
    api.get<BrokerMetrics>('/broker/metrics'),
    api.get<BrokerClient[]>('/broker/clients'),
    api.get<AclDenial[]>('/broker/acl-denials'),
    api.get<BrokerConfig>('/broker/config'),
    // v1.1 블록은 하나가 실패해도 나머지 화면은 그린다
    api.get<DriftView>('/broker/diff').catch(() => null),
    api.get<RetainedView>('/broker/retained').catch(() => null),
    api.get<License>('/broker/license').catch(() => null),
  ])
  if (df) drift.value = df
  if (rt) retained.value = rt
  if (lc) license.value = lc
  listeners.value = l
  metrics.value = m
  clients.value = c
  denials.value = d
  setConfig(cf)
})

async function saveLimits() {
  if (!(await confirm('한도를 바꿉니다. 원본(site.yaml)을 먼저 고친 뒤 브로커에 적용합니다.'))) return
  busy.value = 'limits'
  const r = await act(
    () => api.put<BrokerConfig & { note?: string }>('/broker/limits', {
      edgeMessagesRate: limits.edgeMessagesRate, edgeMaxConnRate: limits.edgeMaxConnRate, extMessagesRate: limits.extMessagesRate,
      bridgeQueueLen: limits.bridgeQueueLen,
    }),
    '한도를 변경했습니다 (site.yaml → 브로커)',
  )
  if (r?.note) ElMessage.info(r.note)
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

// ---- 설정 어긋남 (스펙 04 §4.4) ----
async function checkNow() {
  busy.value = 'diff'
  const r = await act(() => api.get<DriftView>('/broker/diff?refresh=true'))
  busy.value = ''
  if (r) drift.value = r
}
async function revert(items: DriftItem[] | null) {
  const what = items === null ? `차이 ${drift.value?.count ?? 0}건을 모두` : `${items[0].path} 을(를)`
  const how = items === null ? '원본대로 맞춥니다(되돌리기·삭제·재적용)' : ACTION_LABEL[items[0].action]
  if (!(await confirm(`${what} ${how}. 원본: ${drift.value?.source ?? 'site.yaml'}`))) return
  busy.value = 'revert'
  const r = await act(() => api.post<RevertResult>('/broker/diff/revert', items === null ? { all: true } : { ids: items.map((i) => i.id) }))
  busy.value = ''
  if (r) {
    drift.value = r.diff
    const failed = r.reverted.filter((x) => !x.ok)
    if (failed.length) ElMessage.warning(`${failed.length}건은 맞추지 못했습니다: ${failed[0].message ?? ''}`)
    else ElMessage.success(`${r.reverted.length}건을 원본대로 맞췄습니다`)
  }
  refresh()
}

// ---- retained (스펙 04 §8.2.1) ----
function contentText(m: RetainedMessage): string {
  return typeof m.content === 'string' ? m.content : JSON.stringify(m.content)
}
async function deleteRetained(m: RetainedMessage) {
  const reason = await askReason(`retained 메시지를 지웁니다: ${m.topic}\n지우기 전 내용은 감사 기록에 남습니다.`)
  if (!reason) return
  const r = await act(() => api.del<{ stateRepublished?: boolean }>('/broker/retained' + qs({ topic: m.topic, reason })), 'retained 메시지를 지웠습니다')
  if (r && r.stateRepublished !== undefined) {
    ;(r.stateRepublished ? ElMessage.success : ElMessage.warning)(
      r.stateRepublished ? '브리지가 현재 STATE를 다시 발행했습니다' : '브리지가 STATE를 다시 발행하지 않았습니다. D6 브리지를 확인하세요',
    )
  }
  refresh()
}

// ---- 세션 큐 비우기 (스펙 04 §8.2.1): 버려질 건수를 보여 주고 다시 확인 ----
function purgeable(c: BrokerClient): boolean {
  return !!site.value && (c.clientId === `bridge-${site.value}` || c.clientId.startsWith(`ext-adapter-${site.value}`))
}
async function purge(c: BrokerClient) {
  const reason = await askReason(
    `세션 큐를 비웁니다: ${c.clientId}\n큐에 있던 메시지는 잃습니다(엣지는 다시 보내지 않습니다). 큐가 잘못된 메시지로 막혀 흐름이 멈춘 경우에만 쓰세요.`,
  )
  if (!reason) return
  const path = `/broker/sessions/${encodeURIComponent(c.clientId)}/purge`
  const pre = await act(() => api.post<PurgeResult>(path, { reason }))
  if (!pre || !pre.confirmToken) return
  if (!(await confirm(`메시지 ${pre.discard}건(큐 ${pre.queued}, 전달 중 ${pre.inflight})이 버려집니다. 실행 뒤 사이트 엣지 전체에 Rebirth를 요청합니다. 계속할까요?`, '다시 확인'))) return
  busy.value = 'purge'
  const r = await act(() => api.post<PurgeResult>(path, { reason, confirm: pre.confirmToken }))
  busy.value = ''
  if (r?.executed) {
    ElMessage.success(`세션 큐를 비웠습니다. Rebirth 요청 ${r.rebirth?.requested.length ?? 0}대` + (r.rebirth?.skipped.length ? `, 보내지 못함 ${r.rebirth.skipped.length}대` : ''))
  }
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
    <template #header>
      <span class="card-title">설정 어긋남 (원본 {{ drift?.source ?? 'site.yaml' }} ↔ 브로커)</span>
      <el-tag style="margin-left: 8px" size="small" :type="(drift?.count ?? 0) > 0 ? 'danger' : 'success'">{{ drift?.count ?? '-' }}건</el-tag>
      <span class="muted" style="margin-left: 8px">마지막 검사 {{ fmtTime(drift?.checkedAt) }} · 주기 {{ fmtDuration((drift?.intervalMs ?? 0) / 1000) }}</span>
      <span style="float: right">
        <el-button size="small" :loading="busy === 'diff'" @click="checkNow">지금 검사</el-button>
        <el-button size="small" type="primary" :disabled="!auth.can('admin') || !(drift?.count)" :loading="busy === 'revert'" @click="revert(null)">모두 원본대로</el-button>
      </span>
    </template>
    <el-alert v-if="drift?.lastError" type="warning" :closable="false" :title="`주기 검사 실패: ${drift.lastError}`" style="margin-bottom: 8px" />
    <el-table :data="drift?.items ?? []" size="small" border empty-text="원본과 실제 설정이 같습니다">
      <el-table-column label="종류" width="130"><template #default="{ row }">{{ KIND_LABEL[row.kind] ?? row.kind }}</template></el-table-column>
      <el-table-column prop="path" label="항목" min-width="220" show-overflow-tooltip />
      <el-table-column label="원본" min-width="160" show-overflow-tooltip><template #default="{ row }"><span class="mono">{{ row.expected ?? '(없음)' }}</span></template></el-table-column>
      <el-table-column label="실제" min-width="160" show-overflow-tooltip><template #default="{ row }"><span class="mono">{{ row.actual ?? '(없음)' }}</span></template></el-table-column>
      <el-table-column prop="note" label="비고" min-width="140" show-overflow-tooltip />
      <el-table-column label="" width="150">
        <template #default="{ row }">
          <el-button size="small" :type="row.action === 'DELETE' ? 'danger' : 'primary'" plain :disabled="!auth.can('admin') || !!busy" @click="revert([row])">
            {{ ACTION_LABEL[row.action] ?? row.action }}
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <div v-for="n in drift?.notes ?? []" :key="n" class="muted" style="margin-top: 6px">※ {{ n }}</div>
    <div class="muted" style="margin-top: 6px">
      EMQX 자체 대시보드로 설정을 바꾸지 않습니다. 장애 대응으로 직접 바꿨다면 24시간 안에 site.yaml에 반영하거나 여기서 되돌립니다. 원본에 없는 항목을 남기려면 site.yaml·템플릿에 반영한 뒤 재적용합니다.
    </div>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">버전·라이선스</span></template>
    <el-descriptions v-if="license" :column="4" size="small" border>
      <el-descriptions-item label="버전">EMQX {{ license.version ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="에디션">{{ license.editionLabel }}</el-descriptions-item>
      <el-descriptions-item label="라이선스 만료일">
        <span v-if="license.expiryAt">
          {{ fmtTime(license.expiryAt).slice(0, 10) }}
          <el-tag size="small" :type="license.expiryAlarm ? 'danger' : 'success'">{{ license.daysLeft }}일 남음</el-tag>
        </span>
        <span v-else>해당 없음</span>
      </el-descriptions-item>
      <el-descriptions-item label="접속 수 / 한도">
        {{ fmtNum(license.connections) }} / {{ license.maxConnections === null ? '한도 없음' : fmtNum(license.maxConnections) }}
        <el-tag v-if="license.usagePct !== null" size="small" :type="license.connectionAlarm ? 'danger' : 'success'">{{ license.usagePct }}%</el-tag>
      </el-descriptions-item>
      <el-descriptions-item v-if="license.source" label="값의 출처" :span="4">{{ license.source }}{{ license.customer ? ' · ' + license.customer : '' }}</el-descriptions-item>
    </el-descriptions>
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
      <el-table-column label="" width="130">
        <template #default="{ row }">
          <el-button v-if="purgeable(row)" size="small" type="danger" plain :disabled="!auth.can('admin') || !!busy" :loading="busy === 'purge'" @click="purge(row)">
            세션 큐 비우기
          </el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header>
      <span class="card-title">retained 메시지 ({{ retained?.messages.length ?? 0 }})</span>
      <span class="muted" style="margin-left: 8px">범위: {{ (retained?.filters ?? []).join(', ') }} — 이 밖의 토픽은 보이지 않고 지울 수도 없습니다</span>
    </template>
    <el-table :data="retained?.messages ?? []" size="small" border max-height="300" empty-text="retained 메시지 없음">
      <el-table-column prop="topic" label="토픽" min-width="260" show-overflow-tooltip />
      <el-table-column prop="size" label="크기(B)" width="90" />
      <el-table-column label="저장 시각" width="170"><template #default="{ row }">{{ fmtTime(row.storedAt) }}</template></el-table-column>
      <el-table-column label="내용" min-width="280" show-overflow-tooltip><template #default="{ row }"><span class="mono">{{ contentText(row) }}</span></template></el-table-column>
      <el-table-column label="" width="90">
        <template #default="{ row }">
          <el-button size="small" type="danger" plain :disabled="!auth.can('admin')" @click="deleteRetained(row)">삭제</el-button>
        </template>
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
          <el-form-item label="ext 발행 한도"><el-input v-model="limits.extMessagesRate" placeholder="100/s" :disabled="!auth.can('admin')" /></el-form-item>
          <el-form-item label="브리지 세션 큐 길이"><el-input v-model="limits.bridgeQueueLen" placeholder="200000" :disabled="!auth.can('admin')" /></el-form-item>
          <el-form-item label="원본"><span class="mono">{{ config?.source ?? 'site.yaml' }}</span></el-form-item>
          <el-form-item label="마지막 적용">{{ fmtTime(config?.lastAppliedAt) }} {{ config?.lastAppliedBy ?? '' }}</el-form-item>
          <el-form-item>
            <el-button type="primary" :disabled="!auth.can('admin')" :loading="busy === 'limits'" @click="saveLimits">한도 변경</el-button>
          </el-form-item>
        </el-form>
      </el-card>
    </el-col>
    <el-col :span="15">
      <el-card class="card" shadow="never">
        <template #header><span class="card-title">원본 ACL (site.yaml·템플릿에서 생성, 사이트 {{ config?.site ?? '-' }})</span></template>
        <pre class="pre">{{ config?.acl || '(없음)' }}</pre>
      </el-card>
    </el-col>
  </el-row>
</template>
