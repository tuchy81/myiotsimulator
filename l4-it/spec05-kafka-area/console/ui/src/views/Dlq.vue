<script setup lang="ts">
// K8 DLQ·미매핑: 사유별·엣지별 건수, 추세, 표본 레코드 / 내보내기 (재처리는 2차)
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { api, query } from '../api'
import { fmtNum, fmtTimeMs, pretty, showError } from '../util'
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
          <el-table-column :label="kind === 'dlq' ? '사유 (dlqReason)' : '원본 메트릭 (sourceMetric)'"><template #default="{ row }"><span class="mono">{{ row[reasonKey] }}</span></template></el-table-column>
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
        <el-table-column label="사유" min-width="160"><template #default="{ row }">{{ row.headers.dlqReason ?? row.headers.sourceMetric ?? '-' }}</template></el-table-column>
      </el-table>
    </div>
  </template>
</template>
