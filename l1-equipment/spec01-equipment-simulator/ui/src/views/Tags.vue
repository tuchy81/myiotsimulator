<template>
  <div class="card">
    <h3>태그</h3>
    <div class="row" style="margin-bottom: 10px">
      <el-select v-model="store.selected" placeholder="가상 PLC" style="width: 180px">
        <el-option v-for="p in store.plcs" :key="p.deviceId" :label="p.deviceId" :value="p.deviceId" />
      </el-select>
      <el-input v-model="filter" placeholder="이름으로 찾기" clearable style="width: 240px" />
      <span class="muted">{{ filtered.length }}개 · 1초마다 갱신</span>
    </div>
    <el-table :data="paged" size="small" border empty-text="태그가 없습니다" @row-click="open" style="cursor: pointer">
      <el-table-column label="이름 (OPC UA 노드 ID)" min-width="260">
        <template #default="{ row }"><span class="mono">{{ row.name }}</span></template>
      </el-table-column>
      <el-table-column prop="type" label="타입" width="80" />
      <el-table-column label="현재값" width="150" align="right">
        <template #default="{ row }"><b class="mono">{{ fmtValue(row.value) }}</b> <span class="muted">{{ row.unit || '' }}</span></template>
      </el-table-column>
      <el-table-column label="품질" width="110">
        <template #default="{ row }"><el-tag size="small" :type="qType(row.quality)">{{ row.quality }}</el-tag></template>
      </el-table-column>
      <el-table-column label="모델" width="110">
        <template #default="{ row }">{{ row.model?.kind }}</template>
      </el-table-column>
      <el-table-column label="Modbus" width="110">
        <template #default="{ row }"><span v-if="row.modbus !== null" class="mono">HR {{ row.modbus }} ({{ row.words }}w)</span><span v-else class="muted">없음</span></template>
      </el-table-column>
      <el-table-column label="상태" min-width="150">
        <template #default="{ row }">
          <el-tag v-if="row.manual" size="small" type="warning" style="margin-right: 4px">값 직접 지정</el-tag>
          <el-tag v-if="row.frozen" size="small" type="danger" style="margin-right: 4px">멈춤</el-tag>
          <el-tag v-if="row.burst" size="small" type="warning" style="margin-right: 4px">버스트</el-tag>
          <el-tag v-if="row.writableByCommand" size="small" type="info">명령 {{ row.writableByCommand }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="시각" width="120">
        <template #default="{ row }"><span class="mono">{{ fmtTime(row.sourceTimestamp) }}</span></template>
      </el-table-column>
    </el-table>
    <el-pagination v-if="filtered.length > pageSize" v-model:current-page="page" :page-size="pageSize" :total="filtered.length"
      layout="prev, pager, next" style="margin-top: 10px" />

    <el-drawer v-model="drawer" :title="current?.name" size="620px" @closed="closeDrawer">
      <template v-if="current">
        <el-descriptions :column="2" size="small" border>
          <el-descriptions-item label="현재값"><b class="mono">{{ fmtValue(current.value) }}</b> {{ current.unit || '' }}</el-descriptions-item>
          <el-descriptions-item label="품질"><el-tag size="small" :type="qType(current.quality)">{{ current.quality }}</el-tag></el-descriptions-item>
          <el-descriptions-item label="노드 ID"><span class="mono">{{ current.nodeId }}</span></el-descriptions-item>
          <el-descriptions-item label="Modbus">{{ current.modbus !== null ? `HR ${current.modbus}, ${current.words}워드` : '없음' }}</el-descriptions-item>
        </el-descriptions>

        <h4>최근 60초 추세</h4>
        <TrendChart :points="trend" />

        <h4>값 직접 지정 <span class="muted">(모델 일시 정지)</span></h4>
        <div class="row">
          <el-input v-model="manualValue" placeholder="값" style="width: 180px" @keyup.enter="setValue" />
          <el-button type="primary" @click="setValue">지정</el-button>
          <el-button :disabled="!current.manual" @click="release">해제하고 모델 다시 돌리기</el-button>
        </div>

        <h4>모델 편집</h4>
        <div class="row" style="margin-bottom: 8px">
          <el-select v-model="modelKind" style="width: 180px" @change="fillTemplate">
            <el-option v-for="k in kinds" :key="k" :label="k" :value="k" />
          </el-select>
          <span class="muted">종류를 고르면 매개변수 틀이 채워집니다</span>
        </div>
        <el-input v-model="modelJson" type="textarea" :rows="7" class="mono" spellcheck="false" />
        <div class="row" style="margin-top: 8px"><el-button type="primary" @click="saveModel">모델 적용</el-button></div>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { api, fmtTime, fmtValue } from '../api'
import { poll, useSimStore } from '../store'
import TrendChart from '../components/TrendChart.vue'

const store = useSimStore()
const tags = ref<any[]>([])
const filter = ref('')
const page = ref(1)
const pageSize = 50
const drawer = ref(false)
const currentName = ref('')
const trend = ref<any[]>([])
const manualValue = ref('')
const modelKind = ref('constant')
const modelJson = ref('')

// 스펙 01 §4.2 모델 8종의 매개변수 틀
const templates: Record<string, any> = {
  constant: { kind: 'constant', value: 0 },
  sine: { kind: 'sine', min: 0, max: 100, periodSec: 30, noise: 0 },
  ramp: { kind: 'ramp', from: 0, to: 100, durationSec: 60, repeat: true },
  randomWalk: { kind: 'randomWalk', start: 50, step: 0.5, min: 0, max: 100 },
  step: { kind: 'step', values: [0, 1, 2], dwellSec: [5, 120, 10] },
  counter: { kind: 'counter', start: 0, incPerSec: 1, rollover: 100000 },
  csvReplay: { kind: 'csvReplay', file: 'sample-motor-temp.csv', column: 'temp', speed: 1 },
  formula: { kind: 'formula', expr: 'tag("\\"DB10\\".\\"Weld\\".\\"Current\\"") * 2' },
}
const kinds = Object.keys(templates)

const filtered = computed(() => tags.value.filter((t) => !filter.value || t.name.toLowerCase().includes(filter.value.toLowerCase())))
const paged = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize))
const current = computed(() => tags.value.find((t) => t.name === currentName.value))
const qType = (q: string) => (q === 'GOOD' ? 'success' : q === 'UNCERTAIN' ? 'warning' : 'danger')

async function load() {
  if (!store.selected) return
  tags.value = await api.tags(store.selected)
  if (drawer.value && currentName.value) trend.value = (await api.trend(store.selected, currentName.value)).points
}

function open(row: any) {
  currentName.value = row.name
  modelKind.value = row.model?.kind || 'constant'
  modelJson.value = JSON.stringify(row.model, null, 2)
  manualValue.value = ''
  trend.value = []
  drawer.value = true
  load()
}

function closeDrawer() { currentName.value = '' }

function fillTemplate() { modelJson.value = JSON.stringify(templates[modelKind.value], null, 2) }

async function act(fn: () => Promise<any>, ok: string) {
  try {
    await fn()
    ElMessage.success(ok)
    await load()
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

function setValue() {
  const raw = manualValue.value.trim()
  if (raw === '') return ElMessage.warning('값을 입력하세요')
  const v = raw === 'true' ? true : raw === 'false' ? false : isNaN(Number(raw)) ? raw : Number(raw)
  act(() => api.setValue(store.selected, currentName.value, v), '값을 지정했습니다')
}

function release() { act(() => api.releaseValue(store.selected, currentName.value), '값 지정을 풀었습니다') }

function saveModel() {
  let m: any
  try {
    m = JSON.parse(modelJson.value)
  } catch {
    return ElMessage.error('모델 JSON 형식이 잘못되었습니다')
  }
  act(() => api.setModel(store.selected, currentName.value, m), '모델을 적용했습니다')
}

watch(() => store.selected, () => { page.value = 1; drawer.value = false; load() })
watch(filter, () => (page.value = 1))
let stop = () => {}
onMounted(() => (stop = poll(load, 1000)))
onUnmounted(() => stop())
</script>

<style scoped>
h4 { margin: 18px 0 8px; font-size: 14px; }
</style>
