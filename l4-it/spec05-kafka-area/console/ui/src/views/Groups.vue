<script setup lang="ts">
// K6 컨슈머 그룹: 그룹별 랙(건수와 초), 멤버, 추세
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useAuth } from '../stores/auth'
import { api } from '../api'
import { fmtNum, fmtSeconds, fmtTime, showError } from '../util'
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
// v1.1 오프셋 재설정 (admin, 스펙 05 §6.6): 멤버 0명인 그룹만, bridge-* 는 대상이 아니다
const auth = useAuth()
const isAdmin = () => auth.can('admin')
const reset = reactive({ open: false, mode: 'time', hoursAgo: 1, topic: '', partition: 0, offset: 0, reason: '', plan: null as any, busy: false })
const resettable = computed(() => selected.value && selected.value.members === 0 && !String(selected.value.groupId).startsWith('bridge-'))

function openReset() {
  Object.assign(reset, { open: true, mode: 'time', hoursAgo: 1, topic: selected.value?.topics?.[0] ?? '', partition: 0, offset: 0, reason: '', plan: null })
}
function resetBody() {
  return reset.mode === 'time'
    ? { toTimestamp: reset.plan?.toTimestamp ?? Date.now() - reset.hoursAgo * 3600000 }
    : { topic: reset.topic, partition: reset.partition, toOffset: reset.offset }
}
async function previewReset() {
  reset.busy = true
  reset.plan = null
  try {
    reset.plan = await api.post(`/groups/${encodeURIComponent(selected.value.groupId)}/offsets/preview`, resetBody())
  } catch (e) {
    showError(e)
  } finally {
    reset.busy = false
  }
}
async function doReset() {
  if (!reset.reason.trim()) {
    ElMessage.warning('사유는 필수입니다')
    return
  }
  reset.busy = true
  try {
    await api.post(`/groups/${encodeURIComponent(selected.value.groupId)}/offsets/reset`, { ...resetBody(), reason: reset.reason, confirmToken: reset.plan.confirmToken })
    ElMessage.success('오프셋을 재설정했습니다')
    reset.open = false
    await load(true)
  } catch (e) {
    showError(e)
  } finally {
    reset.busy = false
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
      <div v-if="isAdmin()" style="margin: 10px 0">
        <el-button type="warning" size="small" :disabled="!resettable" @click="openReset">오프셋 재설정</el-button>
        <span class="hint" style="margin-left: 8px">{{ resettable ? '서비스가 정지한(멤버 0명) 그룹입니다' : String(selected.groupId).startsWith('bridge-') ? 'bridge-* 그룹은 재설정할 수 없습니다 (명령이 다시 내려가거나 빠집니다)' : '멤버가 있는 그룹은 재설정할 수 없습니다. 서비스를 먼저 정지하세요' }}</span>
      </div>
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

  <el-dialog v-model="reset.open" :title="`오프셋 재설정: ${selected?.groupId ?? ''}`" width="760px">
    <el-form label-width="110px">
      <el-form-item label="옮길 곳">
        <el-radio-group v-model="reset.mode" @change="reset.plan = null">
          <el-radio value="time">시각</el-radio>
          <el-radio value="offset">오프셋</el-radio>
        </el-radio-group>
      </el-form-item>
      <el-form-item v-if="reset.mode === 'time'" label="몇 시간 전"><el-input-number v-model="reset.hoursAgo" :min="0" :max="720" @change="reset.plan = null" /><span class="hint" style="margin-left: 8px">그룹의 모든 파티션을 그 시각의 위치로</span></el-form-item>
      <template v-else>
        <el-form-item label="토픽"><el-select v-model="reset.topic" style="width: 360px" @change="reset.plan = null"><el-option v-for="t in selected?.topics ?? []" :key="t" :value="t" :label="t" /></el-select></el-form-item>
        <el-form-item label="파티션 / 오프셋"><el-input-number v-model="reset.partition" :min="0" @change="reset.plan = null" /> <el-input-number v-model="reset.offset" :min="0" style="margin-left: 8px" @change="reset.plan = null" /></el-form-item>
      </template>
      <el-form-item><el-button :loading="reset.busy" @click="previewReset">영향 미리 보기</el-button></el-form-item>
    </el-form>
    <template v-if="reset.plan">
      <el-alert :type="reset.plan.lossTotal ? 'error' : 'warning'" :closable="false" :title="`다시 읽을 건수 ${fmtNum(reset.plan.rereadTotal)} · 건너뛰는 건수(유실) ${fmtNum(reset.plan.lossTotal)}`">
        <div v-for="(t, i) in reset.plan.impact" :key="i">{{ t }}</div>
        <div v-if="reset.plan.toTimestamp" class="hint">기준 시각 {{ fmtTime(reset.plan.toTimestamp) }}</div>
      </el-alert>
      <el-table :data="reset.plan.partitions" size="small" max-height="240" style="margin-top: 8px">
        <el-table-column label="토픽" min-width="200"><template #default="{ row }"><span class="mono">{{ row.topic }}</span></template></el-table-column>
        <el-table-column label="파티션" prop="partition" width="80" />
        <el-table-column label="지금" prop="committed" width="100" />
        <el-table-column label="옮길 곳" prop="target" width="100" />
        <el-table-column label="다시 읽음" prop="reread" width="100" />
        <el-table-column label="건너뜀 (유실)" width="120"><template #default="{ row }"><span :style="{ color: row.skipped ? '#f56c6c' : '' }">{{ row.skipped }}</span></template></el-table-column>
      </el-table>
      <el-input v-model="reset.reason" placeholder="사유 (필수, 감사 기록에 남습니다)" style="margin-top: 10px" />
    </template>
    <template #footer>
      <el-button @click="reset.open = false">취소</el-button>
      <el-button type="danger" :disabled="!reset.plan || !reset.reason.trim()" :loading="reset.busy" @click="doReset">위 영향을 확인했고, 재설정합니다</el-button>
    </template>
  </el-dialog>
</template>
