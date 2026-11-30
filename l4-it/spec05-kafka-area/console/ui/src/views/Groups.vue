<script setup lang="ts">
// K6 컨슈머 그룹: 그룹별 랙(건수와 초), 멤버, 추세
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api } from '../api'
import { fmtNum, fmtSeconds, showError } from '../util'
import TrendBars from '../components/TrendBars.vue'

const groups = ref<any[]>([])
const loading = ref(false)
const selected = ref<any>(null)
const open = ref(false)
let timer: number | undefined

async function load(fresh = false) {
  loading.value = true
  try {
    groups.value = await api.get('/groups' + (fresh ? '?fresh=true' : ''))
    if (open.value && selected.value) await select(selected.value.groupId)
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}
async function select(id: string) {
  try {
    selected.value = await api.get(`/groups/${encodeURIComponent(id)}/lag`)
    open.value = true
  } catch (e) {
    showError(e)
  }
}
const lagTrend = computed(() => (selected.value?.trend ?? []).map((t: any) => ({ ts: t.ts, value: t.lag })))
const secTrend = computed(() => (selected.value?.trend ?? []).map((t: any) => ({ ts: t.ts, value: t.lagSeconds })))

onMounted(() => {
  load()
  timer = window.setInterval(() => load(), 30000)
})
onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <h2 class="page-title">컨슈머 그룹 <span class="code">K6 · 30초마다 표본</span></h2>
  <div class="toolbar">
    <span class="hint">랙(초) = 지금 − 그룹이 다음에 읽을 레코드의 시각. 60초를 넘으면 경보가 납니다.</span>
    <span class="spacer" />
    <el-button :loading="loading" @click="load(true)">지금 다시 재기</el-button>
  </div>
  <div class="section">
    <el-table :data="groups" size="small" empty-text="컨슈머 그룹이 없습니다" @row-click="(row: any) => select(row.groupId)" style="cursor: pointer">
      <el-table-column label="그룹" min-width="220"><template #default="{ row }"><span class="mono">{{ row.groupId }}</span></template></el-table-column>
      <el-table-column label="상태" prop="state" width="120" />
      <el-table-column label="멤버" prop="members" width="80" />
      <el-table-column label="토픽" min-width="260"><template #default="{ row }"><span class="mono">{{ row.topics.join(', ') }}</span></template></el-table-column>
      <el-table-column label="랙 (건)" width="120"><template #default="{ row }">{{ fmtNum(row.totalLag) }}</template></el-table-column>
      <el-table-column label="랙 (초)" width="130">
        <template #default="{ row }"><span :style="{ color: row.lagSeconds > 60 ? '#f56c6c' : '' }">{{ fmtSeconds(row.lagSeconds) }}</span></template>
      </el-table-column>
    </el-table>
  </div>

  <el-drawer v-model="open" :title="`그룹 ${selected?.groupId ?? ''}`" size="720px">
    <template v-if="selected">
      <el-descriptions :column="4" size="small" border>
        <el-descriptions-item label="상태">{{ selected.state }}</el-descriptions-item>
        <el-descriptions-item label="멤버">{{ selected.members }}</el-descriptions-item>
        <el-descriptions-item label="랙 (건)">{{ fmtNum(selected.totalLag) }}</el-descriptions-item>
        <el-descriptions-item label="랙 (초)">{{ fmtSeconds(selected.lagSeconds) }}</el-descriptions-item>
      </el-descriptions>
      <h4>추세 — 랙 (건)</h4>
      <TrendBars :points="lagTrend" unit="건" />
      <h4>추세 — 랙 (초)</h4>
      <TrendBars :points="secTrend" unit="초" />
      <h4>멤버</h4>
      <el-table :data="selected.memberList" size="small" empty-text="붙어 있는 멤버가 없습니다">
        <el-table-column label="clientId" prop="clientId" />
        <el-table-column label="호스트" prop="host" width="160" />
        <el-table-column label="파티션" prop="partitions" width="90" />
      </el-table>
      <h4>파티션별</h4>
      <el-table :data="selected.partitions" size="small" max-height="420">
        <el-table-column label="토픽" min-width="220"><template #default="{ row }"><span class="mono">{{ row.topic }}</span></template></el-table-column>
        <el-table-column label="파티션" prop="partition" width="80" />
        <el-table-column label="커밋" width="100"><template #default="{ row }">{{ fmtNum(row.committed) }}</template></el-table-column>
        <el-table-column label="끝" width="100"><template #default="{ row }">{{ fmtNum(row.endOffset) }}</template></el-table-column>
        <el-table-column label="랙 (건)" width="90"><template #default="{ row }">{{ fmtNum(row.lag) }}</template></el-table-column>
        <el-table-column label="랙 (초)" width="100"><template #default="{ row }">{{ fmtSeconds(row.lagSeconds) }}</template></el-table-column>
        <el-table-column label="담당" prop="owner" min-width="120" />
      </el-table>
    </template>
  </el-drawer>
</template>
