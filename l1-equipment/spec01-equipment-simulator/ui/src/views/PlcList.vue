<template>
  <div>
    <div class="card">
      <h3>설비 목록</h3>
      <div class="row muted" style="margin-bottom: 10px" v-if="info">
        <span>가상 PLC {{ info.plcs }}대</span><span>태그 {{ info.tags }}개</span><span>seed {{ info.seed }}</span>
        <span>틱 {{ info.tick }}</span>
        <span>틱 지터 p95 {{ info.tickJitterP95Ms?.toFixed(1) }} ms (최대 {{ info.tickJitterMaxMs?.toFixed(1) }} ms)</span>
      </div>
      <el-table :data="store.plcs" size="small" border empty-text="가상 PLC가 없습니다">
        <el-table-column prop="deviceId" label="장치" width="110" />
        <el-table-column prop="template" label="템플릿" width="110" />
        <el-table-column label="상태" width="110">
          <template #default="{ row }">
            <el-tag :type="row.status === 'RUNNING' ? 'success' : row.status === 'DISCONNECTED' ? 'danger' : 'info'" size="small">
              {{ statusText[row.status] || row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="OPC UA 엔드포인트" min-width="220">
          <template #default="{ row }">
            <template v-if="row.opcua.enabled !== false">
              <span class="mono">{{ row.opcua.endpoint }}</span>
              <div class="muted">ns={{ row.opcua.namespaceIndex }} · 보안 {{ row.opcua.security }}</div>
            </template>
            <span v-else class="muted">꺼짐</span>
            <div v-for="p in otherProtocols(row)" :key="p.name" class="muted">{{ p.name }} <span class="mono">{{ p.endpoint }}</span></div>
          </template>
        </el-table-column>
        <el-table-column label="Modbus TCP" width="150">
          <template #default="{ row }">
            <template v-if="row.modbus.enabled !== false">
              <span class="mono">포트 {{ row.modbus.port }}</span>
              <div class="muted">HR 0–{{ row.modbus.registers - 1 }}</div>
            </template>
            <span v-else class="muted">꺼짐</span>
          </template>
        </el-table-column>
        <el-table-column label="명령 영역" min-width="170">
          <template #default="{ row }">
            <span class="mono">{{ row.command.base }}</span>
            <div class="muted">Modbus HR {{ row.command.modbusBase }}–{{ row.command.modbusBase + 12 }}</div>
          </template>
        </el-table-column>
        <el-table-column prop="tagCount" label="태그 수" width="80" align="right" />
        <el-table-column label="접속 중인 클라이언트" width="170">
          <template #default="{ row }">OPC UA {{ row.opcua.clients }} · Modbus {{ row.modbus.clients }}<span v-for="p in otherProtocols(row)" :key="p.name"> · {{ p.name }} {{ p.clients }}</span></template>
        </el-table-column>
        <el-table-column label="진행 중인 장애" min-width="140">
          <template #default="{ row }">
            <el-tag v-for="k in row.activeFaults" :key="k" type="warning" size="small" style="margin-right: 4px">{{ k }}</el-tag>
            <span v-if="!row.activeFaults.length" class="muted">없음</span>
          </template>
        </el-table-column>
        <el-table-column label="" width="90">
          <template #default="{ row }"><el-button size="small" link type="primary" @click="openTags(row.deviceId)">태그 보기</el-button></template>
        </el-table-column>
      </el-table>
    </div>

    <div class="card" v-if="info">
      <h3>선택 모듈 (일반 MQTT 장치 · LoRa LNS)</h3>
      <el-descriptions :column="2" size="small" border>
        <el-descriptions-item label="일반 MQTT 장치">
          <el-tag size="small" :type="info.modules.mqttDevices.enabled ? 'success' : 'info'">{{ info.modules.mqttDevices.enabled ? '켜짐' : '꺼짐' }}</el-tag>
          <span v-if="info.modules.mqttDevices.enabled" class="muted" style="margin-left: 8px">
            {{ info.modules.mqttDevices.brokerUrl }} · {{ info.modules.mqttDevices.connected ? '접속됨' : '접속 안 됨' }} · 발행 {{ info.modules.mqttDevices.published }}건
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="LoRa LNS">
          <el-tag size="small" :type="info.modules.lns.enabled ? 'success' : 'info'">{{ info.modules.lns.enabled ? '켜짐' : '꺼짐' }}</el-tag>
          <span v-if="info.modules.lns.enabled" class="muted" style="margin-left: 8px">
            {{ info.modules.lns.brokerUrl }} · {{ info.modules.lns.connected ? '접속됨' : '접속 안 됨' }} · 센서 {{ info.modules.lns.sensors }}개 · uplink {{ info.modules.lns.published }}건
          </span>
        </el-descriptions-item>
      </el-descriptions>
    </div>
  </div>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { api } from '../api'
import { poll, useSimStore } from '../store'

const store = useSimStore()
const router = useRouter()
const info = ref<any>(null)
const statusText: Record<string, string> = { RUNNING: '동작 중', DISCONNECTED: '접속 끊김', STARTING: '여는 중' }

// opcua·modbus 밖의 프로토콜 서버 (B16-9, 예: demo)
function otherProtocols(row: any): any[] {
  return (row.protocols || []).filter((p: any) => p.name !== 'opcua' && p.name !== 'modbus')
}

function openTags(id: string) {
  store.selected = id
  router.push('/tags')
}

let stop = () => {}
onMounted(() => (stop = poll(async () => { info.value = await api.info() }, 2000)))
onUnmounted(() => stop())
</script>
