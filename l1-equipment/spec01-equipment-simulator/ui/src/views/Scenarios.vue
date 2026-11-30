<template>
  <div>
    <div class="card">
      <h3>시나리오</h3>
      <div class="row" style="margin-bottom: 10px">
        <span>배속</span>
        <el-input-number v-model="speed" :min="0.1" :max="600" :step="1" controls-position="right" style="width: 120px" />
        <span class="muted">단계 시각과 장애 지속 시간을 이 배수만큼 줄입니다 (예: 10분 끊김을 60배속으로 약 12초)</span>
      </div>
      <el-table :data="scenarios" size="small" border empty-text="시나리오가 없습니다">
        <el-table-column label="이름" width="220">
          <template #default="{ row }"><b>{{ row.title || row.name }}</b><div class="muted mono">{{ row.name }}</div></template>
        </el-table-column>
        <el-table-column prop="description" label="내용" min-width="320" />
        <el-table-column prop="stepCount" label="단계" width="70" align="right" />
        <el-table-column label="길이" width="150">
          <template #default="{ row }">{{ row.durationSec }}초 <span class="muted" v-if="speed !== 1">→ 약 {{ (row.durationSec / speed).toFixed(0) }}초</span></template>
        </el-table-column>
        <el-table-column label="" width="90">
          <template #default="{ row }"><el-button size="small" type="primary" @click="run(row.name)">실행</el-button></template>
        </el-table-column>
      </el-table>
    </div>

    <div class="card">
      <h3>실행 이력</h3>
      <el-table :data="runs" size="small" border empty-text="실행한 시나리오가 없습니다" highlight-current-row @row-click="(r: any) => (selected = r.id)" style="cursor: pointer">
        <el-table-column prop="id" label="실행 ID" width="100" />
        <el-table-column label="시나리오" min-width="200"><template #default="{ row }">{{ row.title || row.name }}</template></el-table-column>
        <el-table-column label="상태" width="110"><template #default="{ row }"><el-tag size="small" :type="rType(row.status)">{{ rText[row.status] || row.status }}</el-tag></template></el-table-column>
        <el-table-column label="진행" width="110"><template #default="{ row }">{{ row.steps.filter((s: any) => s.finishedAt).length }} / {{ row.steps.length }}</template></el-table-column>
        <el-table-column label="시작" width="120"><template #default="{ row }"><span class="mono">{{ fmtTime(row.startedAt) }}</span></template></el-table-column>
        <el-table-column label="끝" width="120"><template #default="{ row }"><span class="mono">{{ fmtTime(row.endedAt) }}</span></template></el-table-column>
        <el-table-column prop="speed" label="배속" width="70" align="right" />
        <el-table-column label="" width="170">
          <template #default="{ row }">
            <el-link type="primary" :href="`/api/scenarios/runs/${row.id}`" target="_blank" @click.stop>결과 JSON</el-link>
            <el-button v-if="row.status === 'RUNNING'" size="small" link type="danger" style="margin-left: 10px" @click.stop="cancel(row.id)">중단</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="card" v-if="current">
      <h3>단계별 진행 — {{ current.title || current.name }} ({{ current.id }})</h3>
      <el-table :data="current.steps" size="small" border>
        <el-table-column label="#" width="50" align="right"><template #default="{ row }">{{ row.index + 1 }}</template></el-table-column>
        <el-table-column prop="at" label="시각" width="80" />
        <el-table-column label="종류" width="80"><template #default="{ row }">{{ row.type === 'do' ? '실행' : '확인' }}</template></el-table-column>
        <el-table-column label="내용" min-width="320"><template #default="{ row }"><span class="mono">{{ JSON.stringify(row.spec) }}</span></template></el-table-column>
        <el-table-column label="결과" width="100"><template #default="{ row }"><el-tag size="small" :type="sType(row.status)">{{ sText[row.status] || row.status }}</el-tag></template></el-table-column>
        <el-table-column label="실행 시각" width="120"><template #default="{ row }"><span class="mono">{{ fmtTime(row.startedAt) }}</span></template></el-table-column>
        <el-table-column prop="message" label="메시지" min-width="220" />
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, fmtTime } from '../api'
import { poll } from '../store'

const scenarios = ref<any[]>([])
const runs = ref<any[]>([])
const selected = ref('')
const speed = ref(1)
const current = computed(() => runs.value.find((r) => r.id === selected.value))

const rText: Record<string, string> = { RUNNING: '실행 중', PASSED: '모두 성공', FAILED: '실패 있음', CANCELLED: '중단됨' }
const rType = (s: string) => (s === 'PASSED' ? 'success' : s === 'FAILED' ? 'danger' : s === 'RUNNING' ? 'primary' : 'info')
const sText: Record<string, string> = { PENDING: '대기', RUNNING: '진행 중', OK: '성공', FAIL: '실패', SKIPPED: '건너뜀' }
const sType = (s: string) => (s === 'OK' ? 'success' : s === 'FAIL' ? 'danger' : s === 'RUNNING' ? 'primary' : 'info')

async function load() {
  runs.value = await api.runs()
  if (!scenarios.value.length) scenarios.value = await api.scenarios()
}

async function run(name: string) {
  try {
    const r = await api.runScenario(name, speed.value)
    selected.value = r.id
    ElMessage.success(`시나리오를 시작했습니다 (${r.id})`)
    await load()
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

async function cancel(id: string) {
  try {
    await api.cancelRun(id)
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

let stop = () => {}
onMounted(() => (stop = poll(load, 1000)))
onUnmounted(() => stop())
</script>
