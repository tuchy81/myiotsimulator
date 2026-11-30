<template>
  <div>
    <div class="card">
      <h3>명령 로그</h3>
      <div class="row" style="margin-bottom: 10px">
        <el-select v-model="plcFilter" placeholder="모든 PLC" clearable style="width: 180px">
          <el-option v-for="p in store.plcs" :key="p.deviceId" :label="p.deviceId" :value="p.deviceId" />
        </el-select>
        <span class="muted">받은 명령 {{ log.length }}건 · 1초마다 갱신</span>
      </div>
      <el-table :data="log" size="small" border empty-text="받은 명령이 없습니다">
        <el-table-column label="받은 시각" width="120"><template #default="{ row }"><span class="mono">{{ fmtTime(row.receivedAt) }}</span></template></el-table-column>
        <el-table-column prop="plc" label="PLC" width="100" />
        <el-table-column prop="seq" label="SEQ" width="80" align="right" />
        <el-table-column prop="code" label="CODE" width="80" align="right" />
        <el-table-column label="VALUE" width="100" align="right"><template #default="{ row }">{{ fmtValue(row.value) }}</template></el-table-column>
        <el-table-column label="판정" width="110">
          <template #default="{ row }"><el-tag size="small" :type="vType(row.verdict)">{{ vText[row.verdict] || row.verdict }}</el-tag></template>
        </el-table-column>
        <el-table-column label="사유" width="70" align="right"><template #default="{ row }">{{ row.reason || '-' }}</template></el-table-column>
        <el-table-column prop="detail" label="인터록 판정" min-width="260" />
        <el-table-column label="ACK" width="90"><template #default="{ row }">{{ delta(row, row.ackAt) }}</template></el-table-column>
        <el-table-column label="NAK" width="90"><template #default="{ row }">{{ delta(row, row.nakAt) }}</template></el-table-column>
        <el-table-column label="DONE" width="90"><template #default="{ row }">{{ delta(row, row.doneAt) }}</template></el-table-column>
        <el-table-column label="RESULT" width="100" align="right"><template #default="{ row }">{{ fmtValue(row.result) }}</template></el-table-column>
        <el-table-column label="대상 태그" min-width="200"><template #default="{ row }"><span class="mono">{{ row.targetTag || '-' }}</span></template></el-table-column>
      </el-table>
      <div class="muted" style="margin-top: 6px">ACK·NAK·DONE 열은 요청(REQ=1)을 받은 뒤 지난 시간입니다.</div>
    </div>

    <div class="card">
      <h3>명령 영역 현재 값 <span class="muted">— {{ store.selected }}</span></h3>
      <div class="row" style="margin-bottom: 10px">
        <el-select v-model="store.selected" style="width: 180px">
          <el-option v-for="p in store.plcs" :key="p.deviceId" :label="p.deviceId" :value="p.deviceId" />
        </el-select>
      </div>
      <el-table v-if="area" :data="area.fields" size="small" border>
        <el-table-column prop="name" label="이름" width="130" />
        <el-table-column label="OPC UA 노드 ID" min-width="260"><template #default="{ row }"><span class="mono">{{ row.nodeId }}</span></template></el-table-column>
        <el-table-column label="Modbus" width="130"><template #default="{ row }"><span class="mono">HR {{ row.modbus }} ({{ row.words }}w)</span></template></el-table-column>
        <el-table-column prop="type" label="타입" width="90" />
        <el-table-column label="엣지 기준" width="90"><template #default="{ row }">{{ row.access === 'W' ? '쓰기' : '읽기' }}</template></el-table-column>
        <el-table-column label="값" width="120" align="right"><template #default="{ row }"><b class="mono">{{ fmtValue(row.value) }}</b></template></el-table-column>
      </el-table>
    </div>

    <div class="card">
      <h3>시험 명령 보내기 <span class="muted">— 시뮬레이터가 엣지 역할로 핸드셰이크를 한 번 수행합니다</span></h3>
      <div class="row">
        <span>명령 번호</span><el-input-number v-model="test.code" :min="0" :max="65535" controls-position="right" style="width: 130px" />
        <span>값</span><el-input-number v-model="test.value" controls-position="right" style="width: 130px" />
        <el-checkbox v-model="test.heartbeat">HB_EDGE 갱신</el-checkbox>
        <el-button type="primary" :loading="sending" @click="send">{{ store.selected }} 에 보내기</el-button>
      </div>
      <pre v-if="result" class="mono result">{{ JSON.stringify(result, null, 2) }}</pre>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api, fmtTime, fmtValue } from '../api'
import { poll, useSimStore } from '../store'

const store = useSimStore()
const log = ref<any[]>([])
const area = ref<any>(null)
const plcFilter = ref('')
const test = reactive({ code: 1201, value: 250, heartbeat: true })
const sending = ref(false)
const result = ref<any>(null)

const vText: Record<string, string> = { ACCEPT: '수락', NAK: '거부', TIMEOUT: '무응답', DUPLICATE: '재전송' }
const vType = (v: string) => (v === 'ACCEPT' ? 'success' : v === 'NAK' ? 'danger' : v === 'TIMEOUT' ? 'warning' : 'info')
const delta = (row: any, at?: string) => (at ? `+${new Date(at).getTime() - new Date(row.receivedAt).getTime()} ms` : '-')

async function load() {
  log.value = await api.commands(plcFilter.value || undefined)
  if (store.selected) area.value = await api.commandArea(store.selected)
}

async function send() {
  sending.value = true
  try {
    result.value = await api.testCommand(store.selected, { ...test })
  } catch (e: any) {
    ElMessage.error(e.message)
  }
  sending.value = false
  await load()
}

let stop = () => {}
onMounted(() => (stop = poll(load, 1000)))
onUnmounted(() => stop())
</script>

<style scoped>
.result { background: #f5f7fa; border: 1px solid #ebeef5; border-radius: 4px; padding: 10px; margin: 12px 0 0; }
</style>
