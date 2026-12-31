<script setup lang="ts">
// K7 레코드 뷰어: 토픽·파티션·오프셋·시간 범위·키로 조회. raw 는 Sparkplug 를 풀어서 표시 / 조회 결과 내보내기
import { computed, onMounted, reactive, ref } from 'vue'
import { api, query } from '../api'
import { fmtNum, fmtTime, fmtTimeMs, pretty, showError } from '../util'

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

// v1.1 키 흐름 추적 (스펙 05 §6.7): 특정 엣지·장치의 데이터가 Kafka 의 어디까지 왔는지. 메트릭 이름과 값은 보여주지 않는다
const sites = ref<string[]>([])
const tr = reactive({ site: '', key: '', busy: false, data: null as any, error: '' })
async function trace() {
  if (!tr.site || !tr.key.trim()) {
    tr.error = '사이트와 key(엣지 또는 엣지/장치)를 넣으세요'
    return
  }
  tr.busy = true
  tr.error = ''
  try {
    tr.data = await api.get('/trace' + query({ site: tr.site, key: tr.key.trim() }))
  } catch (e: any) {
    tr.error = e.message
    tr.data = null
  } finally {
    tr.busy = false
  }
}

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
    sites.value = (await api.get('/sites')).map((s: any) => s.site)
    if (sites.value.length) tr.site = sites.value[0]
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
    <div class="hint">조건을 주지 않으면 가장 최근 레코드부터 보여줍니다. 오프셋과 시간 범위는 함께 쓸 수 없습니다. raw 토픽은 같은 key 의 최신 BIRTH(iiot.device.birth.{site})로 alias 를 이름으로 바꿔 보여줍니다. jid·tier 는 B02 업링크 신뢰성 헤더(저널 행 번호 범위, live/backfill)입니다. std 토픽은 헤더 contentType 이 Protobuf 이면 Protobuf StdRecord 로 풉니다.</div>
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
      <el-table-column label="jid" width="140"><template #default="{ row }"><span class="mono">{{ row.jid ?? '-' }}</span></template></el-table-column>
      <el-table-column label="tier" width="90">
        <template #default="{ row }"><el-tag v-if="row.tier" size="small" :type="row.tier === 'backfill' ? 'warning' : 'success'">{{ row.tier }}</el-tag><span v-else>-</span></template>
      </el-table-column>
      <el-table-column label="brokerRecvTs" width="200"><template #default="{ row }">{{ fmtTimeMs(row.brokerRecvTs) }}</template></el-table-column>
      <el-table-column label="수집 지연" width="100"><template #default="{ row }">{{ row.collectDelayMs != null ? row.collectDelayMs + 'ms' : '-' }}</template></el-table-column>
      <el-table-column label="형식" prop="format" width="100" />
      <el-table-column label="크기" width="90"><template #default="{ row }">{{ fmtNum(row.size) }}B</template></el-table-column>
    </el-table>
  </div>

  <div class="section">
    <h3>키 흐름 추적 <span class="hint">· 엣지나 장치의 데이터가 Kafka 의 어디까지 왔는지 봅니다. 사이트 콘솔의 메시지 흐름 추적과 이어서 봅니다. 메트릭 이름과 값은 보여주지 않습니다 (값은 위의 레코드 조회로)</span></h3>
    <el-form inline @submit.prevent="trace">
      <el-form-item label="사이트"><el-select v-model="tr.site" style="width: 180px"><el-option v-for="s in sites" :key="s" :label="s" :value="s" /></el-select></el-form-item>
      <el-form-item label="key"><el-input v-model="tr.key" placeholder="WELD-EDGE-012 또는 WELD-EDGE-012/PLC-03" clearable style="width: 320px" /></el-form-item>
      <el-form-item><el-button type="primary" :loading="tr.busy" @click="trace">추적</el-button></el-form-item>
    </el-form>
    <el-alert v-if="tr.error" :title="tr.error" type="error" :closable="false" />
    <template v-if="tr.data">
      <el-descriptions :column="3" size="small" border>
        <el-descriptions-item label="파티션"><b>{{ tr.data.partition.partition }}</b> / {{ tr.data.partition.partitions }} <span class="hint">({{ tr.data.partition.topic }}, key 해시)</span></el-descriptions-item>
        <el-descriptions-item label="최신 BIRTH">
          <el-tag :type="tr.data.birth.present ? 'success' : 'danger'" size="small">{{ tr.data.birth.present ? '있음' : '없음' }}</el-tag>
          <span v-if="tr.data.birth.present"> {{ fmtTime(tr.data.birth.timestamp) }} (파티션 {{ tr.data.birth.partition }}, 오프셋 {{ tr.data.birth.offset }})</span>
        </el-descriptions-item>
        <el-descriptions-item label="마지막 헬스">{{ fmtTime(tr.data.health.lastAt) }} <span class="hint">(최근 {{ tr.data.health.windowMinutes }}분)</span></el-descriptions-item>
        <el-descriptions-item label="마지막 접속">{{ tr.data.lifecycle.lastConnect ? tr.data.lifecycle.lastConnect.type + ' ' + fmtTime(tr.data.lifecycle.lastConnect.timestamp) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="마지막 끊김">{{ tr.data.lifecycle.lastDisconnect ? tr.data.lifecycle.lastDisconnect.type + ' ' + fmtTime(tr.data.lifecycle.lastDisconnect.timestamp) : '-' }}</el-descriptions-item>
        <el-descriptions-item label="seq 건너뜀">
          <el-tag :type="tr.data.raw.seqGapTotal ? 'danger' : 'success'" size="small">{{ tr.data.raw.seqGapTotal }}건 ({{ tr.data.raw.seqGaps.length }}곳)</el-tag>
        </el-descriptions-item>
      </el-descriptions>
      <div class="grid2" style="margin-top: 10px">
        <div>
          <h4>이 파티션에서 각 컨슈머 그룹이 읽은 위치</h4>
          <el-table :data="tr.data.groups" size="small" empty-text="이 파티션을 읽은 그룹이 없습니다">
            <el-table-column label="그룹"><template #default="{ row }"><span class="mono">{{ row.groupId }}</span></template></el-table-column>
            <el-table-column label="읽은 위치" prop="committed" width="110" />
            <el-table-column label="끝" prop="endOffset" width="110" />
            <el-table-column label="랙" prop="lag" width="90" />
          </el-table>
        </div>
        <div>
          <h4>표준·미매핑·DLQ 쪽 도착 여부 (2차부터)</h4>
          <el-table :data="tr.data.downstream" size="small">
            <el-table-column label="토픽"><template #default="{ row }"><span class="mono">{{ row.topic }}</span></template></el-table-column>
            <el-table-column label="도착" width="90"><template #default="{ row }"><el-tag :type="row.arrived ? 'success' : 'info'" size="small">{{ row.exists === false ? '토픽 없음' : row.arrived ? '있음' : '없음' }}</el-tag></template></el-table-column>
            <el-table-column label="최근 1시간" prop="matchedLastHour" width="100" />
            <el-table-column label="전체 레코드" prop="totalRecords" width="110" />
          </el-table>
        </div>
      </div>
      <h4>최근 머리 정보 {{ tr.data.raw.count }}건 <span class="hint">(최근 {{ tr.data.raw.windowMinutes }}분, 최대 {{ tr.data.raw.max }}건) · {{ tr.data.raw.seqNote }}</span></h4>
      <el-table :data="tr.data.raw.records" size="small" max-height="360" empty-text="최근 1시간에 이 key 의 레코드가 없습니다" :row-class-name="({ row }: any) => (row.seqGap ? 'warning-row' : '')">
        <el-table-column label="오프셋" prop="offset" width="100" />
        <el-table-column label="기록 시각" width="200"><template #default="{ row }">{{ fmtTimeMs(row.timestamp) }}</template></el-table-column>
        <el-table-column label="msgType" prop="msgType" width="100" />
        <el-table-column label="seq" width="150"><template #default="{ row }">{{ row.seq }} <el-tag v-if="row.seqGap" type="danger" size="small">앞에서 {{ row.seqGap }}건 건너뜀</el-tag></template></el-table-column>
        <el-table-column label="크기" width="90"><template #default="{ row }">{{ fmtNum(row.size) }}B</template></el-table-column>
        <el-table-column label="brokerRecvTs" width="200"><template #default="{ row }">{{ fmtTimeMs(row.brokerRecvTs) }}</template></el-table-column>
        <el-table-column label="수집 지연"><template #default="{ row }">{{ row.collectDelayMs != null ? row.collectDelayMs + 'ms' : '-' }}</template></el-table-column>
      </el-table>
    </template>
  </div>
</template>
