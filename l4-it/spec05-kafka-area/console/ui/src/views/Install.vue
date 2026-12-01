<script setup lang="ts">
// K1 설치 점검: 클러스터 연결, 브로커 수, 설정 기준 충족 여부, 카탈로그 적용 상태 + 초기 설정 마법사
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { certStateType, fmtDays, fmtTime, showError } from '../util'

const check = ref<any>(null)
const loading = ref(false)
const applying = ref(false)
const applyResult = ref<any>(null)
// v1.1: 버전·인증서 만료일, 클러스터 기준 어긋남과 되돌리기, 관리자 계정 사용
const info = ref<any>(null)
const cdiff = ref<any>(null)
const adminUse = ref<any>(null)
const reverting = ref(false)

async function loadExtra() {
  try {
    ;[info.value, cdiff.value, adminUse.value] = await Promise.all([api.get('/cluster/info'), api.get('/cluster/diff'), api.get('/cluster/admin-use')])
  } catch (e) {
    // 카탈로그 적용 전에는 읽기 전용 계정에 권한이 없어 볼 수 없다
    info.value = cdiff.value = null
  }
}

async function revert() {
  try {
    await ElMessageBox.confirm('동적으로 바뀐 브로커 설정을 지워 kafka-area.yaml 의 기준으로 되돌립니다. 정적 설정이 다른 것은 되돌릴 수 없습니다 (다시 설치).', '클러스터 기준 되돌리기', {
      confirmButtonText: '되돌리기', cancelButtonText: '취소', type: 'warning',
    })
  } catch {
    return
  }
  reverting.value = true
  try {
    const r = await api.post('/cluster/diff/revert', {})
    ElMessage[r.driftCount ? 'warning' : 'success'](`되돌림 ${r.reverted.length}건, 되돌릴 수 없음 ${r.notRevertible.length}건, 남은 차이 ${r.driftCount}건`)
    await loadExtra()
  } catch (e) {
    showError(e)
  } finally {
    reverting.value = false
  }
}

const items = computed<any[]>(() => check.value?.items ?? [])
const groups = computed(() => {
  const m = new Map<string, any[]>()
  for (const i of items.value) m.set(i.group, [...(m.get(i.group) ?? []), i])
  return [...m.entries()].map(([name, list]) => ({ name, list }))
})
const item = (id: string) => items.value.find((i) => i.id === id)
const connected = computed(() => !!check.value?.connected && item('db')?.ok)
const criteriaOk = computed(() => items.value.filter((i) => i.group.startsWith('클러스터') && i.level === 'MUST').every((i) => i.ok))
const catalogOk = computed(() => !!item('topics')?.ok && !!item('acls')?.ok)
// 마법사 단계: 0 연결 → 1 기준 → 2 카탈로그 적용 → 3 완료
const step = computed(() => (!connected.value ? 0 : !criteriaOk.value ? 1 : !catalogOk.value ? 2 : 4))

async function load() {
  loading.value = true
  try {
    check.value = await api.get('/install/check')
    await loadExtra()
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}

async function apply() {
  try {
    await ElMessageBox.confirm(
      '카탈로그(topics.yaml, acls.yaml)의 토픽과 계정·ACL 을 클러스터에 만듭니다. 이미 있는 것은 그대로 두고, 파티션 증가는 하지 않습니다.',
      '카탈로그 적용',
      { confirmButtonText: '적용', cancelButtonText: '취소', type: 'info' },
    )
  } catch {
    return
  }
  applying.value = true
  try {
    const r = await api.post('/install/apply')
    applyResult.value = r
    check.value = r.check
    await loadExtra()
    ElMessage.success(`토픽 ${r.topics.applied}건, ACL ${r.acls.createdCount}건을 적용했습니다`)
  } catch (e) {
    showError(e)
  } finally {
    applying.value = false
  }
}

onMounted(load)
</script>

<template>
  <h2 class="page-title">설치 점검 <span class="code">K1 · 초기 설정 마법사</span></h2>

  <div class="section">
    <el-steps :active="step" finish-status="success" align-center>
      <el-step title="연결 점검" description="Kafka(mTLS), 콘솔 DB" />
      <el-step title="클러스터 기준" description="복제, TLS, 인가, 자동 생성 끔" />
      <el-step title="카탈로그 적용" description="토픽, 계정·ACL" />
      <el-step title="완료" description="차이 0건" />
    </el-steps>
    <div style="margin-top: 16px; display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
      <el-button :loading="loading" @click="load">다시 점검</el-button>
      <el-button type="primary" :disabled="!connected || catalogOk" :loading="applying" @click="apply">카탈로그 적용</el-button>
      <span v-if="step === 0" class="hint">Kafka 또는 DB 에 연결하지 못했습니다. 아래 '연결' 항목을 확인하세요.</span>
      <span v-else-if="step === 1" class="hint">클러스터 설정이 기준과 다릅니다. kafka-area.yaml 과 설치 구성을 확인하세요. (카탈로그 적용은 할 수 있습니다)</span>
      <span v-else-if="step === 2" class="hint">카탈로그를 적용하면 설치가 끝납니다.</span>
      <el-tag v-else type="success">설치 완료 — 카탈로그와 클러스터가 같습니다</el-tag>
      <span class="hint" style="margin-left: auto">점검 시각 {{ fmtTime(check?.checkedAt) }}</span>
    </div>
  </div>

  <div v-if="check" class="section">
    <h3>설치 설정 (kafka-area.yaml)</h3>
    <el-descriptions :column="4" size="small" border>
      <el-descriptions-item label="사업부">{{ check.area.division }}</el-descriptions-item>
      <el-descriptions-item label="부트스트랩"><span class="mono">{{ check.area.bootstrap }}</span></el-descriptions-item>
      <el-descriptions-item label="컨트롤러 / 브로커">{{ check.area.controllers }} / {{ check.area.brokers }}</el-descriptions-item>
      <el-descriptions-item label="복제 / min.insync">{{ check.area.replicationFactor }} / {{ check.area.minInsyncReplicas }}</el-descriptions-item>
      <el-descriptions-item label="인증">{{ check.area.authMode }}</el-descriptions-item>
      <el-descriptions-item label="계약 버전">{{ check.area.contractVer }}</el-descriptions-item>
      <el-descriptions-item label="카탈로그 위치"><span class="mono">{{ check.area.catalogSource }}</span></el-descriptions-item>
      <el-descriptions-item label="개발 덧씌움">{{ check.area.overlays.length ? check.area.overlays.join(', ') : '없음' }}</el-descriptions-item>
    </el-descriptions>
  </div>

  <div v-if="info" class="section">
    <h3>버전과 인증서 만료일</h3>
    <el-descriptions :column="3" size="small" border>
      <el-descriptions-item label="Kafka">{{ info.kafka.version ?? '-' }} <span class="hint">({{ info.kafka.interBrokerProtocolVersion ?? '-' }}, metadata.version {{ info.kafka.metadataVersionLevel ?? '-' }})</span></el-descriptions-item>
      <el-descriptions-item label="설치 이미지"><span class="mono">{{ info.kafka.image ?? '-' }}</span></el-descriptions-item>
      <el-descriptions-item label="스키마 레지스트리">{{ info.schemaRegistry.configured ? (info.schemaRegistry.version ?? '확인 실패') : '없음 (선택 구성요소)' }}</el-descriptions-item>
    </el-descriptions>
    <el-table :data="info.certificates" size="small" style="margin-top: 10px">
      <el-table-column label="종류" prop="kind" width="150" />
      <el-table-column label="이름" prop="name" min-width="220" />
      <el-table-column label="만료일" width="170"><template #default="{ row }">{{ fmtTime(row.notAfter) }}</template></el-table-column>
      <el-table-column label="남은 기간" width="150"><template #default="{ row }"><el-tag :type="certStateType[row.state]" size="small">{{ row.notAfter ? fmtDays(row.daysLeft) : '모름' }}</el-tag></template></el-table-column>
      <el-table-column label="출처" prop="source" min-width="160" />
      <el-table-column label="주체" min-width="240"><template #default="{ row }"><span class="mono">{{ row.subject ?? row.error ?? row.hint ?? '-' }}</span></template></el-table-column>
    </el-table>
    <div class="hint" style="margin-top: 6px">만료 {{ info.certWarnDays }}일 전부터 경보합니다. 브리지 인증서는 사이트 온보딩 화면에서 등록합니다.</div>
  </div>

  <div v-if="cdiff" class="section">
    <h3>클러스터 기준 어긋남 <el-tag :type="cdiff.driftCount ? 'danger' : 'success'" size="small">{{ cdiff.driftCount }}건</el-tag>
      <el-button size="small" type="warning" style="margin-left: 10px" :disabled="!cdiff.driftCount" :loading="reverting" @click="revert">원본으로 되돌리기</el-button>
    </h3>
    <div class="hint" style="margin-bottom: 6px">원본: <span class="mono">{{ cdiff.source }}</span>. 설정 변경은 콘솔(카탈로그)로만 합니다. 명령줄 도구로 직접 바꿨다면 24시간 안에 원본에 반영하거나 되돌립니다.</div>
    <el-table :data="cdiff.items" size="small">
      <el-table-column label="결과" width="90"><template #default="{ row }"><el-tag :type="row.ok ? 'success' : 'danger'" size="small">{{ row.ok ? '일치' : '어긋남' }}</el-tag></template></el-table-column>
      <el-table-column label="설정" min-width="240"><template #default="{ row }"><span class="mono">{{ row.key }}</span></template></el-table-column>
      <el-table-column label="기준" min-width="200"><template #default="{ row }"><span class="mono">{{ row.expected }}</span></template></el-table-column>
      <el-table-column label="실제 (브로커별 값 · 출처)" min-width="360">
        <template #default="{ row }"><div v-for="(v, id) in row.actual" :key="id" class="mono">{{ id }}: {{ v?.value ?? '-' }} <span class="hint">{{ v?.source }}</span></div></template>
      </el-table-column>
    </el-table>
    <div v-for="(d, i) in cdiff.drift" :key="i" class="hint">브로커 {{ d.brokerId }} · {{ d.key }}: {{ d.hint }}</div>
  </div>

  <div v-if="adminUse" class="section">
    <h3>관리자 계정 사용 <el-tag :type="adminUse.recent.hits ? 'danger' : 'success'" size="small">콘솔 밖 사용 {{ adminUse.recent.hits }}건 (최근 {{ adminUse.holdHours }}시간)</el-tag></h3>
    <div class="hint" style="margin-bottom: 6px">관리자(슈퍼유저) 인증서 <span class="mono">{{ adminUse.principal }}</span> 는 비상용입니다. 콘솔은 관리자 권한이 필요한 동작을 하는 동안만 열고 아래에 기록합니다. 감지: {{ adminUse.status }}</div>
    <el-table v-if="adminUse.externalUse.length" :data="adminUse.externalUse" size="small" max-height="220">
      <el-table-column label="마지막" width="170"><template #default="{ row }">{{ fmtTime(row.last_at) }}</template></el-table-column>
      <el-table-column label="주소" prop="host" width="140" />
      <el-table-column label="요청" prop="request" width="200" />
      <el-table-column label="횟수" prop="hits" width="80" />
      <el-table-column label="예" prop="sample" />
    </el-table>
    <el-table :data="adminUse.consoleSessions" size="small" max-height="260" style="margin-top: 8px" empty-text="콘솔이 관리자 인증서를 연 기록이 없습니다">
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.started_at) }}</template></el-table-column>
      <el-table-column label="사용자" prop="actor" width="100" />
      <el-table-column label="동작" prop="operation" width="180" />
      <el-table-column label="대상" prop="target" min-width="160" />
      <el-table-column label="사유" prop="reason" min-width="240" />
      <el-table-column label="결과" prop="result" width="80" />
    </el-table>
  </div>

  <div v-for="g in groups" :key="g.name" class="section">
    <h3>{{ g.name }}</h3>
    <el-table :data="g.list" size="small" :show-header="true">
      <el-table-column label="결과" width="90">
        <template #default="{ row }">
          <el-tag v-if="row.ok" type="success" size="small">충족</el-tag>
          <el-tag v-else :type="row.level === 'MUST' ? 'danger' : 'warning'" size="small">{{ row.level === 'MUST' ? '미충족' : '권고' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="수준" prop="level" width="80" />
      <el-table-column label="항목" prop="title" min-width="260" />
      <el-table-column label="기준" min-width="160"><template #default="{ row }"><span class="mono">{{ row.expected ?? '-' }}</span></template></el-table-column>
      <el-table-column label="실제" min-width="220"><template #default="{ row }"><span class="mono">{{ row.actual ?? '-' }}</span></template></el-table-column>
      <el-table-column label="안내" min-width="240"><template #default="{ row }"><span class="hint">{{ row.hint }}</span></template></el-table-column>
    </el-table>
  </div>

  <div v-if="applyResult" class="section">
    <h3>방금 적용한 내용</h3>
    <el-table :data="applyResult.topics.results" size="small" max-height="300">
      <el-table-column label="토픽" prop="topic" min-width="260" />
      <el-table-column label="종류" prop="kind" width="170" />
      <el-table-column label="결과" prop="status" width="130" />
      <el-table-column label="설명" prop="detail" min-width="240" />
    </el-table>
    <div class="hint" style="margin-top: 8px">ACL 생성 {{ applyResult.acls.createdCount }}건</div>
  </div>
</template>
