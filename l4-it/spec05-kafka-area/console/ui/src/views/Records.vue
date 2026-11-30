<script setup lang="ts">
// K7 레코드 뷰어: 토픽·파티션·오프셋·시간 범위·키로 조회. raw 는 Sparkplug 를 풀어서 표시 / 조회 결과 내보내기
import { computed, onMounted, reactive, ref } from 'vue'
import { api, query } from '../api'
import { fmtNum, fmtTimeMs, pretty, showError } from '../util'

const topics = ref<any[]>([])
const form = reactive({
  topic: '',
  partition: undefined as number | undefined,
  offset: undefined as number | undefined,
  range: null as [Date, Date] | null,
  key: '',
  limit: 100,
})
const result = ref<any>(null)
const loading = ref(false)
const error = ref('')

const partitions = computed(() => {
  const t = topics.value.find((x) => x.name === form.topic)
  return t ? Array.from({ length: t.partitions }, (_, i) => i) : []
})
const params = computed(() => ({
  topic: form.topic,
  partition: form.partition,
  offset: form.offset,
  from: form.range ? form.range[0].getTime() : undefined,
  to: form.range ? form.range[1].getTime() : undefined,
  key: form.key,
  limit: form.limit,
}))
const shortcuts = [5, 15, 60].map((m) => ({ text: `최근 ${m}분`, value: () => [new Date(Date.now() - m * 60000), new Date()] }))

async function search() {
  if (!form.topic) {
    error.value = '토픽을 고르세요'
    return
  }
  loading.value = true
  error.value = ''
  try {
    result.value = await api.get('/records' + query(params.value))
  } catch (e: any) {
    error.value = e.message
    result.value = null
  } finally {
    loading.value = false
  }
}
function exportAs(format: string) {
  window.open('/api/records/export' + query({ ...params.value, format }), '_blank')
}

onMounted(async () => {
  try {
    topics.value = await api.get('/topics')
    const raw = topics.value.find((t) => t.name.startsWith('iiot.raw.'))
    if (raw) form.topic = raw.name
  } catch (e) {
    showError(e)
  }
})
</script>

<template>
  <h2 class="page-title">레코드 뷰어 <span class="code">K7 · 한 번에 최대 500건, 시간 범위 최대 1시간</span></h2>
  <div class="section">
    <el-form inline label-position="top" @submit.prevent="search">
      <el-form-item label="토픽">
        <el-select v-model="form.topic" filterable placeholder="토픽" style="width: 320px" @change="form.partition = undefined">
          <el-option v-for="t in topics" :key="t.name" :label="t.name" :value="t.name" />
        </el-select>
      </el-form-item>
      <el-form-item label="파티션">
        <el-select v-model="form.partition" clearable placeholder="전체" style="width: 100px">
          <el-option v-for="p in partitions" :key="p" :label="String(p)" :value="p" />
        </el-select>
      </el-form-item>
      <el-form-item label="오프셋 (파티션 필요)">
        <el-input-number v-model="form.offset" :min="0" :controls="false" placeholder="부터" style="width: 130px" />
      </el-form-item>
      <el-form-item label="시간 범위 (최대 1시간)">
        <el-date-picker v-model="form.range" type="datetimerange" :shortcuts="shortcuts" start-placeholder="시작" end-placeholder="끝" style="width: 360px" />
      </el-form-item>
      <el-form-item label="key (포함)">
        <el-input v-model="form.key" placeholder="WELD-EDGE-012/PLC-03" clearable style="width: 220px" />
      </el-form-item>
      <el-form-item label="건수 (최대 500)">
        <el-input-number v-model="form.limit" :min="1" :controls="false" style="width: 100px" />
      </el-form-item>
      <el-form-item label=" ">
        <el-button type="primary" :loading="loading" @click="search">조회</el-button>
        <el-button :disabled="!result?.records.length" @click="exportAs('json')">JSON 내보내기</el-button>
        <el-button :disabled="!result?.records.length" @click="exportAs('csv')">CSV 내보내기</el-button>
      </el-form-item>
    </el-form>
    <div class="hint">조건을 주지 않으면 가장 최근 레코드부터 보여줍니다. 오프셋과 시간 범위는 함께 쓸 수 없습니다. raw 토픽은 같은 key 의 최신 BIRTH(iiot.device.birth.{site})로 alias 를 이름으로 바꿔 보여줍니다.</div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-top: 10px" />
  </div>

  <div v-if="result" class="section">
    <h3>
      결과 {{ result.records.length }}건
      <span class="hint">· 훑은 레코드 {{ fmtNum(result.scanned) }}건<template v-if="result.truncated"> · 한도에 걸려 일부만 보여줍니다 (조건을 좁히세요)</template></span>
    </h3>
    <el-table :data="result.records" size="small" :row-key="(r: any) => r.partition + '-' + r.offset" empty-text="레코드가 없습니다">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div style="padding: 6px 48px">
            <b>헤더</b>
            <div class="mono" style="margin: 4px 0 10px">
              <el-tag v-for="(v, k) in row.headers" :key="k" size="small" type="info" style="margin: 0 6px 4px 0">{{ k }}={{ v }}</el-tag>
            </div>
            <template v-if="row.format === 'sparkplug'">
              <div style="margin-bottom: 6px">
                <b>Sparkplug</b>
                <span class="hint">
                  · payload 시각 {{ fmtTimeMs(row.value.timestamp) }} · seq {{ row.value.seq }} · 수집 지연 {{ row.collectDelayMs ?? '-' }}ms (brokerRecvTs − 메트릭 시각)
                  <template v-if="row.birth"> · 이름 출처 BIRTH 파티션 {{ row.birth.partition }} 오프셋 {{ row.birth.offset }} ({{ fmtTimeMs(row.birth.timestamp) }})</template>
                  <template v-else-if="row.topic.startsWith('iiot.raw.')"> · 같은 key 의 BIRTH 를 찾지 못해 alias 만 보여줍니다</template>
                </span>
              </div>
              <el-table :data="row.value.metrics" size="small" max-height="360">
                <el-table-column label="이름" min-width="200">
                  <template #default="{ row: m }">
                    <span class="mono">{{ m.name ?? '(이름 없음)' }}</span>
                    <el-tag v-if="m.nameFromBirth" size="small" type="success" style="margin-left: 6px">BIRTH</el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="alias" prop="alias" width="80" />
                <el-table-column label="값" min-width="120"><template #default="{ row: m }"><span class="mono">{{ m.value }}</span> {{ m.engUnit ?? '' }}</template></el-table-column>
                <el-table-column label="유형" prop="datatype" width="90" />
                <el-table-column label="품질" prop="quality" width="90" />
                <el-table-column label="메트릭 시각" width="200"><template #default="{ row: m }">{{ fmtTimeMs(m.timestamp) }}</template></el-table-column>
                <el-table-column label="지연 (ms)" prop="delayMs" width="100" />
              </el-table>
            </template>
            <template v-else>
              <b>값 ({{ row.format }})</b>
              <pre class="json">{{ pretty(row.value) }}</pre>
            </template>
          </div>
        </template>
      </el-table-column>
      <el-table-column label="시각" width="200"><template #default="{ row }">{{ fmtTimeMs(row.timestamp) }}</template></el-table-column>
      <el-table-column label="파티션" prop="partition" width="75" />
      <el-table-column label="오프셋" prop="offset" width="95" />
      <el-table-column label="key" min-width="200"><template #default="{ row }"><span class="mono">{{ row.key }}</span></template></el-table-column>
      <el-table-column label="msgType" prop="msgType" width="100" />
      <el-table-column label="seq" prop="seq" width="65" />
      <el-table-column label="brokerRecvTs" width="200"><template #default="{ row }">{{ fmtTimeMs(row.brokerRecvTs) }}</template></el-table-column>
      <el-table-column label="수집 지연" width="100"><template #default="{ row }">{{ row.collectDelayMs != null ? row.collectDelayMs + 'ms' : '-' }}</template></el-table-column>
      <el-table-column label="형식" prop="format" width="100" />
      <el-table-column label="크기" width="90"><template #default="{ row }">{{ fmtNum(row.size) }}B</template></el-table-column>
    </el-table>
  </div>
</template>
