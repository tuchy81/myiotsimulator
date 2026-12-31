<template>
  <div>
    <div class="card">
      <h3>장애 주입 시작</h3>
      <el-form label-width="110px" size="default" style="max-width: 760px">
        <el-form-item label="종류">
          <el-select v-model="form.kind" style="width: 100%">
            <el-option v-for="k in kinds" :key="k.kind" :label="`${k.kind} — ${k.text}`" :value="k.kind" />
          </el-select>
        </el-form-item>
        <el-form-item label="대상 PLC">
          <el-select v-model="form.plc" style="width: 240px" @change="loadTags">
            <el-option label="전체 (*)" value="*" />
            <el-option v-for="p in store.plcs" :key="p.deviceId" :label="p.deviceId" :value="p.deviceId" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="meta.tag" label="대상 태그">
          <el-select v-model="form.tags" multiple filterable collapse-tags collapse-tags-tooltip :disabled="form.plc === '*'"
            placeholder="비우면 그 PLC의 모든 태그" style="width: 100%">
            <el-option v-for="t in tagNames" :key="t" :label="t" :value="t" />
          </el-select>
        </el-form-item>
        <el-form-item label="지속 시간(초)">
          <el-input-number v-model="form.durationSec" :min="0" :step="10" />
          <span class="muted" style="margin-left: 8px">0이면 해제할 때까지</span>
        </el-form-item>
        <el-form-item v-if="form.kind === 'quality'" label="품질">
          <el-radio-group v-model="form.quality"><el-radio value="BAD">BAD</el-radio><el-radio value="UNCERTAIN">UNCERTAIN</el-radio></el-radio-group>
        </el-form-item>
        <el-form-item v-if="form.kind === 'clockSkew'" label="시각 오차(ms)"><el-input-number v-model="form.skewMs" :step="1000" /></el-form-item>
        <el-form-item v-if="form.kind === 'slow'" label="응답 지연(ms)"><el-input-number v-model="form.delayMs" :min="0" :step="100" /></el-form-item>
        <el-form-item v-if="form.kind === 'cmdReject'" label="NAK 사유">
          <el-select v-model="form.reason" style="width: 280px">
            <el-option :value="3" label="3 — 운전 상태가 맞지 않음" /><el-option :value="4" label="4 — 값이 허용 범위를 벗어남" />
            <el-option :value="5" label="5 — 알 수 없는 명령 코드" /><el-option :value="9" label="9 — 엣지 하트비트 없음" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.kind === 'readbackDrift'" label="RESULT 차이"><el-input-number v-model="form.drift" :step="1" /></el-form-item>
        <el-form-item><el-button type="danger" @click="start">장애 시작</el-button></el-form-item>
      </el-form>
    </div>

    <div class="card">
      <h3>진행 중인 장애</h3>
      <el-table :data="faults" size="small" border empty-text="진행 중인 장애가 없습니다">
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column label="종류" width="130"><template #default="{ row }"><el-tag type="warning" size="small">{{ row.kind }}</el-tag></template></el-table-column>
        <el-table-column prop="plc" label="PLC" width="110" />
        <el-table-column label="태그" min-width="220">
          <template #default="{ row }"><span class="mono">{{ row.tag || (row.tags && row.tags.join(', ')) || '-' }}</span></template>
        </el-table-column>
        <el-table-column label="매개변수" min-width="150"><template #default="{ row }">{{ params(row) }}</template></el-table-column>
        <el-table-column label="시작" width="120"><template #default="{ row }"><span class="mono">{{ fmtTime(row.startedAt) }}</span></template></el-table-column>
        <el-table-column label="남은 시간" width="110"><template #default="{ row }">{{ remain(row) }}</template></el-table-column>
        <el-table-column prop="source" label="시작한 곳" width="170" />
        <el-table-column label="" width="80"><template #default="{ row }"><el-button size="small" type="primary" link @click="stopFault(row.id)">해제</el-button></template></el-table-column>
      </el-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, fmtTime } from '../api'
import { poll, useSimStore } from '../store'

const store = useSimStore()
// 스펙 01 §5 장애 9종
const kinds = [
  { kind: 'disconnect', text: '접속 거부·끊기', tag: false },
  { kind: 'quality', text: 'StatusCode를 Bad·Uncertain으로', tag: true },
  { kind: 'freeze', text: '값을 멈춤', tag: true },
  { kind: 'clockSkew', text: 'SourceTimestamp에 오차', tag: false },
  { kind: 'slow', text: '응답을 지연', tag: false },
  { kind: 'burst', text: '100ms마다 전부 변경', tag: true },
  { kind: 'cmdTimeout', text: '명령에 ACK·NAK를 보내지 않음', tag: false },
  { kind: 'cmdReject', text: '명령을 지정 사유로 NAK', tag: false },
  { kind: 'readbackDrift', text: 'CMD_RESULT를 목표값과 다르게', tag: false },
  { kind: 'noResponse', text: '접속은 두고 요청에 응답하지 않음 (모든 프로토콜 서버)', tag: false },
]
const form = reactive<any>({ kind: 'disconnect', plc: '', tags: [], durationSec: 60, quality: 'BAD', skewMs: 5000, delayMs: 1000, reason: 3, drift: 5 })
const meta = computed(() => kinds.find((k) => k.kind === form.kind)!)
const faults = ref<any[]>([])
const tagNames = ref<string[]>([])
const nowMs = ref(Date.now())

async function loadTags() {
  form.tags = []
  tagNames.value = form.plc && form.plc !== '*' ? (await api.tags(form.plc)).map((t: any) => t.name) : []
}

async function start() {
  if (!form.plc) return ElMessage.warning('대상 PLC를 고르세요')
  const f: any = { kind: form.kind, plc: form.plc }
  if (form.durationSec > 0) f.durationSec = form.durationSec
  if (meta.value.tag && form.tags.length) f.tags = form.tags
  if (form.kind === 'quality') f.quality = form.quality
  if (form.kind === 'clockSkew') f.skewMs = form.skewMs
  if (form.kind === 'slow') f.delayMs = form.delayMs
  if (form.kind === 'cmdReject') f.reason = form.reason
  if (form.kind === 'readbackDrift') f.drift = form.drift
  try {
    const r = await api.startFault(f)
    ElMessage.success(`장애를 시작했습니다 (${r.id})`)
    await load()
  } catch (e: any) {
    ElMessage.error(e.message)
  }
}

async function stopFault(id: string) {
  try {
    await api.stopFault(id)
    ElMessage.success('장애를 해제했습니다')
  } catch (e: any) {
    ElMessage.error(e.message)
  }
  await load()
}

function params(f: any) {
  const p: string[] = []
  if (f.quality) p.push(`품질 ${f.quality}`)
  if (f.skewMs != null) p.push(`오차 ${f.skewMs}ms`)
  if (f.delayMs != null) p.push(`지연 ${f.delayMs}ms`)
  if (f.reason != null) p.push(`사유 ${f.reason}`)
  if (f.drift != null) p.push(`차이 ${f.drift}`)
  return p.join(', ') || '-'
}

function remain(f: any) {
  if (!f.endsAt) return '해제할 때까지'
  return Math.max(0, Math.round((new Date(f.endsAt).getTime() - nowMs.value) / 1000)) + '초'
}

async function load() {
  faults.value = await api.faults()
  nowMs.value = Date.now()
  if (!form.plc && store.selected) { form.plc = store.selected; await loadTags() }
}

let stop = () => {}
onMounted(() => (stop = poll(load, 1000)))
onUnmounted(() => stop())
</script>
