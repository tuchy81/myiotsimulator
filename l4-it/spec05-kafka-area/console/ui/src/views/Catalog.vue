<script setup lang="ts">
// K3 토픽 카탈로그: 카탈로그와 실제의 차이(없음, 설정 다름, 카탈로그 밖 토픽), 차이 적용, 파티션 증가 요청
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api, query } from '../api'
import { askReason, confirmed, driftKindLabel, fmtBytes, fmtNum, fmtRetention, fmtTime, pretty, showError } from '../util'

const view = ref<any>(null)
const history = ref<any[]>([])
const loading = ref(false)
const applying = ref(false)
const results = ref<any[]>([])
const part = reactive({ open: false, topic: '', current: 0, target: 0, impact: null as any, confirm: false, busy: false })

// v1.1: 토픽별 크기와 7일 추세, 카탈로그 밖 토픽 삭제(승인 후), 원본을 실제에 맞추기
const usage = ref<any[]>([])
const exceeds = computed<any[]>(() => (view.value?.drift ?? []).filter((d: any) => d.kind === 'PARTITION_EXCEEDS'))
const maxTrend = (row: any) => Math.max(1, ...row.trend.map((t: any) => Number(t.bytes)))

async function deleteExtra(topic: string) {
  const a = await askReason(`카탈로그 밖 토픽 삭제: ${topic}`, true)
  if (!a) return
  try {
    const r = await confirmed(`토픽 삭제 ${topic}`, (confirmToken) => api.del(`/topics/${encodeURIComponent(topic)}`, { ...a, confirmToken }),
      (i) => `토픽 ${i.topic} (레코드 ${i.records}건, ${i.sizeBytes} 바이트)을 지웁니다. 승인자 ${i.approver}. 되돌릴 수 없습니다.`)
    if (r) {
      ElMessage.success(`${topic} 를 지웠습니다`)
      await load()
    }
  } catch (e) {
    showError(e)
  }
}

async function accept(topic: string) {
  const a = await askReason(`원본을 실제에 맞추기: ${topic}`)
  if (!a) return
  try {
    const r = await api.post('/catalog/partitions/accept', { topic, reason: a.reason })
    ElMessage.success(`topics.yaml 의 ${r.entry} 파티션을 ${r.before} → ${r.after} 로 고쳤습니다`)
    await load()
  } catch (e) {
    showError(e)
  }
}

const extra = computed<any[]>(() => (view.value?.drift ?? []).filter((d: any) => d.kind === 'EXTRA'))
const applicable = computed<any[]>(() => (view.value?.drift ?? []).filter((d: any) => d.applicable && !d.needsConfirm))
const needConfirm = computed<any[]>(() => (view.value?.drift ?? []).filter((d: any) => d.needsConfirm))

async function load() {
  loading.value = true
  try {
    ;[view.value, history.value, usage.value] = await Promise.all([api.get('/catalog/diff'), api.get('/catalog/history?limit=50'), api.get('/topics/usage')])
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}

async function apply(confirmPartitionIncrease: boolean) {
  const msg = confirmPartitionIncrease
    ? `파티션 증가 ${needConfirm.value.length}건을 포함해 적용합니다. 파티션을 늘리면 같은 key 의 레코드가 다른 파티션으로 갈 수 있고, 다시 줄일 수 없습니다.`
    : `차이 ${applicable.value.length}건을 카탈로그대로 적용합니다 (없는 토픽 생성, 설정 맞춤). 파티션 증가는 포함하지 않습니다.`
  try {
    await ElMessageBox.confirm(msg, '차이 적용', { confirmButtonText: '적용', cancelButtonText: '취소', type: confirmPartitionIncrease ? 'warning' : 'info' })
  } catch {
    return
  }
  applying.value = true
  try {
    const r = await api.post('/catalog/apply', { confirmPartitionIncrease })
    results.value = r.results
    ElMessage.success(`적용 ${r.applied}건, 건너뜀 ${r.skipped}건, 실패 ${r.failed}건`)
    await load()
  } catch (e) {
    showError(e)
  } finally {
    applying.value = false
  }
}

async function reload() {
  try {
    await api.post('/catalog/reload')
    ElMessage.success('카탈로그 파일을 다시 읽었습니다')
    await load()
  } catch (e) {
    showError(e)
  }
}

function openPartitions(row: any) {
  Object.assign(part, { open: true, topic: row.name, current: row.partitions, target: Math.max(row.expectedPartitions, row.partitions + 1), impact: null, confirm: false })
  loadImpact()
}
async function loadImpact() {
  try {
    part.impact = await api.get('/catalog/partitions/impact' + query({ topic: part.topic, partitions: part.target }))
  } catch (e) {
    showError(e)
  }
}
async function increase() {
  part.busy = true
  try {
    await api.post('/catalog/partitions', { topic: part.topic, partitions: part.target, confirm: part.confirm })
    ElMessage.success(`${part.topic} 파티션을 ${part.target}개로 늘렸습니다`)
    part.open = false
    await load()
  } catch (e) {
    showError(e)
  } finally {
    part.busy = false
  }
}
function status(row: any) {
  if (!row.present) return { label: '없음', type: 'danger' }
  if (row.drift.length) return { label: row.drift.map((d: any) => driftKindLabel[d.kind]).filter((v: string, i: number, a: string[]) => a.indexOf(v) === i).join(', '), type: 'warning' }
  return { label: '정상', type: 'success' }
}

onMounted(load)
</script>

<template>
  <h2 class="page-title">토픽 카탈로그 <span class="code">K3 · 토픽은 손으로 만들지 않습니다. 카탈로그 파일이 원본입니다</span></h2>
  <div class="toolbar">
    <el-tag v-if="view" :type="view.driftCount ? 'warning' : 'success'" size="large">차이 {{ view.driftCount }}건</el-tag>
    <span v-if="view" class="hint">카탈로그 <span class="mono">{{ view.source }}</span> · 계약 {{ view.contractVer }} · 복제 계수 {{ view.replicationFactor }} · 사이트 {{ view.sites.length ? view.sites.join(', ') : '없음' }}</span>
    <span class="spacer" />
    <el-button :loading="loading" @click="load">새로 고침</el-button>
    <el-button @click="reload">카탈로그 다시 읽기</el-button>
    <el-button type="primary" :disabled="!applicable.length" :loading="applying" @click="apply(false)">차이 적용 ({{ applicable.length }})</el-button>
    <el-button v-if="needConfirm.length" type="warning" :loading="applying" @click="apply(true)">파티션 증가 포함 적용 ({{ needConfirm.length }})</el-button>
  </div>

  <el-alert v-if="extra.length" type="warning" :closable="false" style="margin-bottom: 12px" :title="`카탈로그 밖 토픽 ${extra.length}개가 있습니다 (손으로 만든 토픽)`">
    <div v-for="d in extra" :key="d.topic" class="mono">{{ d.topic }} — {{ d.actual }}
      <el-button size="small" type="danger" link @click="deleteExtra(d.topic)">승인 후 삭제</el-button>
    </div>
    <div class="hint">콘솔은 카탈로그 밖 토픽을 자동으로 지우지 않습니다. 사유와 승인자를 남긴 뒤에만 지웁니다.</div>
  </el-alert>
  <el-alert v-if="exceeds.length" type="warning" :closable="false" style="margin-bottom: 12px" :title="`실제 파티션 수가 원본보다 많은 토픽 ${exceeds.length}개`">
    <div v-for="d in exceeds" :key="d.topic" class="mono">{{ d.topic }} — 원본 {{ d.expected }}, 실제 {{ d.actual }}
      <el-button size="small" type="primary" link @click="accept(d.topic)">원본을 실제에 맞추기 (사유)</el-button>
    </div>
    <div class="hint">파티션은 줄일 수 없습니다. 원본(topics.yaml)을 실제에 맞춰 고치고 사유를 남깁니다.</div>
  </el-alert>

  <div v-if="view" class="section">
    <h3>카탈로그 토픽 ({{ view.topics.length }}개)</h3>
    <el-table :data="view.topics" size="small" row-key="name">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div style="padding: 6px 48px">
            <div v-if="!row.drift.length" class="hint">차이 없음</div>
            <div v-for="(d, i) in row.drift" :key="i" class="mono">
              {{ driftKindLabel[d.kind] }}<template v-if="d.key"> · {{ d.key }}</template> — 기대 {{ d.expected ?? '-' }}, 실제 {{ d.actual ?? '-' }}
              <span v-if="!d.applicable" class="hint"> (자동 적용 안 함)</span><span v-else-if="d.needsConfirm" class="hint"> (승인 필요)</span>
            </div>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="토픽" min-width="280"><template #default="{ row }"><span class="mono">{{ row.name }}</span></template></el-table-column>
      <el-table-column label="상태" width="170"><template #default="{ row }"><el-tag :type="status(row).type" size="small">{{ status(row).label }}</el-tag></template></el-table-column>
      <el-table-column label="파티션 (실제 / 카탈로그)" width="170"><template #default="{ row }">{{ row.partitions ?? '-' }} / {{ row.expectedPartitions }}</template></el-table-column>
      <el-table-column label="복제" width="90"><template #default="{ row }">{{ row.rf ?? '-' }} / {{ row.expectedRf }}</template></el-table-column>
      <el-table-column label="정리" width="100"><template #default="{ row }">{{ row.expectedConfigs['cleanup.policy'] }}</template></el-table-column>
      <el-table-column label="보존" width="100"><template #default="{ row }">{{ row.expectedConfigs['retention.ms'] ? fmtRetention(Number(row.expectedConfigs['retention.ms'])) : '-' }}</template></el-table-column>
      <el-table-column label="" width="150">
        <template #default="{ row }"><el-button v-if="row.present" size="small" link type="primary" @click="openPartitions(row)">파티션 증가 요청</el-button></template>
      </el-table-column>
    </el-table>
  </div>

  <div v-if="usage.length" class="section">
    <h3>토픽별 크기와 7일 추세</h3>
    <el-table :data="usage" size="small" max-height="360">
      <el-table-column label="토픽" min-width="260"><template #default="{ row }"><span class="mono">{{ row.topic }}</span> <el-tag v-if="!row.inCatalog" type="warning" size="small">카탈로그 밖</el-tag></template></el-table-column>
      <el-table-column label="크기" width="110"><template #default="{ row }">{{ fmtBytes(row.sizeBytes) }}</template></el-table-column>
      <el-table-column label="레코드 (끝 오프셋 합)" width="160"><template #default="{ row }">{{ fmtNum(row.records) }}</template></el-table-column>
      <el-table-column label="7일 평균" width="110"><template #default="{ row }">{{ fmtBytes(row.avg7dBytes) }}</template></el-table-column>
      <el-table-column label="평균 대비" width="130"><template #default="{ row }"><el-tag v-if="row.surge" type="danger" size="small">급증 {{ row.ratio }}배</el-tag><span v-else>{{ row.ratio ?? '-' }}{{ row.ratio ? '배' : '' }}</span></template></el-table-column>
      <el-table-column label="7일 추세 (일별 최대)" min-width="220">
        <template #default="{ row }">
          <div style="display: flex; align-items: flex-end; gap: 3px; height: 26px">
            <div v-for="t in row.trend" :key="t.day" :title="fmtTime(t.day).slice(0, 10) + ' ' + fmtBytes(Number(t.bytes))"
              :style="{ width: '18px', background: '#409eff', height: Math.max(2, Math.round((Number(t.bytes) / maxTrend(row)) * 26)) + 'px' }" />
            <span v-if="!row.trend.length" class="hint">표본 없음</span>
          </div>
        </template>
      </el-table-column>
    </el-table>
    <div class="hint" style="margin-top: 6px">크기는 브로커 로그 디렉터리의 복제본 합계입니다. 7일 평균의 2배를 넘으면 경보합니다.</div>
  </div>

  <div v-if="results.length" class="section">
    <h3>적용 결과</h3>
    <el-table :data="results" size="small">
      <el-table-column label="토픽" prop="topic" min-width="260" />
      <el-table-column label="종류" width="150"><template #default="{ row }">{{ driftKindLabel[row.kind] }}</template></el-table-column>
      <el-table-column label="결과" prop="status" width="140" />
      <el-table-column label="설명" prop="detail" min-width="300" />
    </el-table>
  </div>

  <div class="section">
    <h3>적용 이력</h3>
    <el-table :data="history" size="small" max-height="320" empty-text="적용 이력이 없습니다">
      <el-table-column type="expand"><template #default="{ row }"><pre class="json">{{ pretty(row.detail ?? '') }}</pre></template></el-table-column>
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
      <el-table-column label="사용자" prop="actor" width="110" />
      <el-table-column label="종류" prop="kind" width="120" />
      <el-table-column label="내용" prop="summary" />
    </el-table>
  </div>

  <el-dialog v-model="part.open" title="파티션 증가 요청" width="620px">
    <el-form label-width="110px">
      <el-form-item label="토픽"><span class="mono">{{ part.topic }}</span></el-form-item>
      <el-form-item label="현재 파티션">{{ part.current }}</el-form-item>
      <el-form-item label="늘릴 개수"><el-input-number v-model="part.target" :min="part.current + 1" :max="512" @change="loadImpact" /></el-form-item>
    </el-form>
    <el-alert v-if="part.impact" type="warning" :closable="false" title="영향">
      <ul style="margin: 4px 0; padding-left: 18px"><li v-for="(t, i) in part.impact.impact" :key="i">{{ t }}</li></ul>
    </el-alert>
    <el-checkbox v-model="part.confirm" style="margin-top: 12px">위 영향을 확인했고, 파티션 증가를 승인합니다</el-checkbox>
    <template #footer>
      <el-button @click="part.open = false">취소</el-button>
      <el-button type="warning" :disabled="!part.confirm" :loading="part.busy" @click="increase">파티션 늘리기</el-button>
    </template>
  </el-dialog>
</template>
