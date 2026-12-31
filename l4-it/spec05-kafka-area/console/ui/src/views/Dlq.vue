<script setup lang="ts">
// K8 DLQ·미매핑: 사유별·엣지별 건수, 추세, 표본 레코드 / 내보내기 (재처리는 2차)
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api, query } from '../api'
import { ElMessage } from 'element-plus'
import { askReason, confirmed, fmtNum, fmtTimeMs, pretty, showError } from '../util'
import { useAuth } from '../stores/auth'
import TrendBars from '../components/TrendBars.vue'

const kind = ref<'dlq' | 'unmapped'>('dlq')
const sites = ref<string[]>([])
const form = reactive({ site: '', minutes: 60 })
const data = ref<any>(null)
const loading = ref(false)

const trend = computed(() => (data.value?.trend ?? []).map((t: any) => ({ ts: t.ts, value: t.count })))
const reasonKey = computed(() => (kind.value === 'dlq' ? 'reason' : 'metric'))

async function load() {
  loading.value = true
  try {
    data.value = await api.get(`/${kind.value}/summary` + query({ site: form.site, minutes: form.minutes }))
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}
// v1.1 운영 조작 (admin, 스펙 05 §6.6): 레코드 삭제(지정 시각 이전만), 폐기 엣지의 birth 키 정리
const auth = useAuth()
const purge = reactive({ before: new Date() as Date | null })
const retire = reactive({ site: '', edge: '' })

async function doPurge() {
  const site = form.site
  if (!site) {
    ElMessage.warning('삭제할 사이트를 고르세요')
    return
  }
  if (!purge.before) {
    ElMessage.warning('어느 시각 이전을 지울지 고르세요')
    return
  }
  const a = await askReason(`${kind.value === 'dlq' ? 'DLQ' : '미매핑'} 레코드 삭제: ${site}`)
  if (!a) return
  try {
    const r = await confirmed('레코드 삭제', (confirmToken) => api.post(`/${kind.value}/purge`, { site, before: purge.before!.getTime(), reason: a.reason, confirmToken }),
      (i) => `${i.topic} 에서 ${i.records}건을 지웁니다 (지정 시각 이전). 사유별 건수는 삭제 전에 감사 기록에 남깁니다. 되돌릴 수 없습니다.`)
    if (r) {
      ElMessage.success(`${r.deleted}건을 지웠습니다`)
      await load()
    }
  } catch (e) {
    showError(e)
  }
}
async function doRetire() {
  if (!retire.site || !retire.edge.trim()) {
    ElMessage.warning('사이트와 엣지 ID 를 넣으세요')
    return
  }
  const a = await askReason(`폐기 엣지의 키 정리: ${retire.edge}`)
  if (!a) return
  try {
    const r = await confirmed('폐기 엣지의 키 정리', (confirmToken) => api.post(`/edges/${retire.site}/${encodeURIComponent(retire.edge.trim())}/retire`, { reason: a.reason, confirmToken }),
      (i) => `${i.topic} 의 key ${i.keys.length}개에 빈 값을 기록합니다. compact 정리 뒤 BIRTH 가 지워집니다.`)
    if (r) ElMessage.success(`key ${r.tombstones.length}개에 빈 값을 기록했습니다`)
  } catch (e) {
    showError(e)
  }
}

function exportTopic(format: string) {
  const site = form.site || sites.value[0]
  if (!site) return
  const topic = (kind.value === 'dlq' ? 'iiot.dlq.' : 'iiot.unmapped.') + site
  window.open('/api/records/export' + query({ topic, limit: 500, format }), '_blank')
}

watch(kind, load)
onMounted(async () => {
  try {
    sites.value = (await api.get('/sites')).map((s: any) => s.site)
    retire.site = sites.value[0] ?? ''
  } catch (e) {
    showError(e)
  }
  load()
})
</script>

<template>
  <h2 class="page-title">DLQ·미매핑 <span class="code">K8 · 재처리는 2차 범위</span></h2>
  <div class="toolbar">
    <el-radio-group v-model="kind">
      <el-radio-button value="dlq">DLQ (iiot.dlq.{site})</el-radio-button>
      <el-radio-button value="unmapped">미매핑 (iiot.unmapped.{site})</el-radio-button>
    </el-radio-group>
    <el-select v-model="form.site" clearable placeholder="모든 사이트" style="width: 180px" @change="load">
      <el-option v-for="s in sites" :key="s" :label="s" :value="s" />
    </el-select>
    <el-select v-model="form.minutes" style="width: 140px" @change="load">
      <el-option :value="15" label="최근 15분" />
      <el-option :value="60" label="최근 1시간" />
      <el-option :value="360" label="최근 6시간" />
      <el-option :value="1440" label="최근 24시간" />
    </el-select>
    <el-button :loading="loading" @click="load">조회</el-button>
    <span class="spacer" />
    <el-button :disabled="!sites.length" @click="exportTopic('json')">JSON 내보내기</el-button>
    <el-button :disabled="!sites.length" @click="exportTopic('csv')">CSV 내보내기</el-button>
  </div>
  <el-alert type="info" :closable="false" style="margin-bottom: 12px"
    title="DLQ 와 미매핑 레코드는 2차의 수집 서비스(C09)가 씁니다. 1차에서는 허브 stub 이 쓰지 않으면 비어 있습니다. 내보내기는 고른 사이트(없으면 첫 사이트)의 최근 500건입니다." />

  <div v-if="auth.can('admin')" class="section">
    <h3>운영 조작 <span class="hint">· admin 전용 · 사유 필수 · 실행 전에 영향 범위를 보여줍니다 · 감사 기록에 남습니다</span></h3>
    <div style="display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 8px">
      <b>레코드 삭제</b>
      <span class="hint">위에서 고른 사이트({{ form.site || '고르지 않음' }})의 {{ kind === 'dlq' ? 'iiot.dlq' : 'iiot.unmapped' }} 토픽에서</span>
      <el-date-picker v-model="purge.before" type="datetime" placeholder="이 시각 이전" style="width: 210px" />
      <span class="hint">이전의 레코드만</span>
      <el-button type="danger" plain @click="doPurge">삭제…</el-button>
      <span class="hint">그 밖의 토픽은 삭제할 수 없습니다.</span>
    </div>
    <div style="display: flex; gap: 10px; align-items: center; flex-wrap: wrap">
      <b>폐기 엣지의 키 정리</b>
      <el-select v-model="retire.site" style="width: 170px"><el-option v-for="s in sites" :key="s" :label="s" :value="s" /></el-select>
      <el-input v-model="retire.edge" placeholder="엣지 ID (예: WELD-EDGE-012)" style="width: 240px" />
      <el-button type="danger" plain @click="doRetire">정리…</el-button>
      <span class="hint">iiot.device.birth.{site} 에서 그 엣지의 key 에 빈 값을 기록합니다. lifecycle 에 7일 이상 사건이 없을 때만 됩니다.</span>
    </div>
  </div>

  <template v-if="data">
    <div class="cards">
      <div class="stat" :class="data.total > 0 ? 'warn' : 'good'">
        <div class="label">{{ kind === 'dlq' ? 'DLQ' : '미매핑' }} 레코드 (최근 {{ data.minutes }}분)</div>
        <div class="value">{{ fmtNum(data.total) }}</div>
        <div class="sub">{{ data.truncated ? '한도(20,000건)에 걸려 일부만 집계' : '전부 집계' }}</div>
      </div>
      <div v-for="s in data.bySite" :key="s.site" class="stat">
        <div class="label">{{ s.site }}</div>
        <div class="value">{{ fmtNum(s.count) }}</div>
      </div>
    </div>
    <el-alert v-for="(e, i) in data.errors" :key="i" :title="e" type="warning" :closable="false" style="margin-bottom: 8px" />
    <div class="grid2">
      <div class="section">
        <h3>{{ kind === 'dlq' ? '사유별' : '메트릭별' }}</h3>
        <el-table :data="data.byReason" size="small" empty-text="없음">
          <el-table-column :label="kind === 'dlq' ? '사유 (dlqReason)' : '원본 메트릭 (unmappedMetrics)'"><template #default="{ row }"><span class="mono">{{ row[reasonKey] }}</span></template></el-table-column>
          <el-table-column label="건수" width="120"><template #default="{ row }">{{ fmtNum(row.count) }}</template></el-table-column>
        </el-table>
      </div>
      <div class="section">
        <h3>엣지별</h3>
        <el-table :data="data.byEdge" size="small" empty-text="없음">
          <el-table-column label="엣지"><template #default="{ row }"><span class="mono">{{ row.edgeNodeId }}</span></template></el-table-column>
          <el-table-column label="건수" width="120"><template #default="{ row }">{{ fmtNum(row.count) }}</template></el-table-column>
        </el-table>
      </div>
    </div>
    <div class="section">
      <h3>추세 (5분 단위)</h3>
      <TrendBars :points="trend" unit="건" :height="80" />
    </div>
    <div class="section">
      <h3>표본 레코드 (최근 {{ data.samples.length }}건)</h3>
      <el-table :data="data.samples" size="small" empty-text="없음">
        <el-table-column type="expand">
          <template #default="{ row }">
            <div style="padding: 6px 48px">
              <div class="mono" style="margin-bottom: 8px"><el-tag v-for="(v, k) in row.headers" :key="k" size="small" type="info" style="margin: 0 6px 4px 0">{{ k }}={{ v }}</el-tag></div>
              <pre class="json">{{ pretty(row.value) }}</pre>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="시각" width="200"><template #default="{ row }">{{ fmtTimeMs(row.timestamp) }}</template></el-table-column>
        <el-table-column label="토픽" min-width="200"><template #default="{ row }"><span class="mono">{{ row.topic }}</span></template></el-table-column>
        <el-table-column label="파티션" prop="partition" width="80" />
        <el-table-column label="오프셋" prop="offset" width="90" />
        <el-table-column label="key" min-width="180"><template #default="{ row }"><span class="mono">{{ row.key }}</span></template></el-table-column>
        <el-table-column label="사유" min-width="160"><template #default="{ row }">{{ row.headers.dlqReason ?? row.headers.unmappedMetrics ?? row.headers.sourceMetric ?? '-' }}</template></el-table-column>
      </el-table>
    </div>
  </template>
</template>
