<script setup lang="ts">
import { ref } from 'vue'
import { api } from '../api'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { Overview } from '../types'
import { fmtNum, fmtTime, usePolling } from '../util'

const ov = ref<Overview | null>(null)
const { error } = usePolling(async () => {
  ov.value = await api.get<Overview>('/overview')
})
</script>

<template>
  <PageHead title="D2 대시보드" :error="error" />
  <template v-if="ov">
    <el-row :gutter="12" class="card">
      <el-col :span="6">
        <el-card shadow="never" class="stat">
          <div class="v">{{ ov.edges.online }} <span style="font-size: 16px; color: #6b7280">/ {{ ov.edges.registered }}</span></div>
          <div class="l">온라인 엣지 / 등록 엣지</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat">
          <div class="v">{{ fmtNum(ov.messagesPerSec) }}</div>
          <div class="l">초당 메시지</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat">
          <div class="v"><StatusTag :ok="ov.state?.online ?? null" yes="STATE 온라인" no="STATE 오프라인" /></div>
          <div class="l">브리지 STATE · {{ fmtTime(ov.state?.timestamp) }}</div>
        </el-card>
      </el-col>
      <el-col :span="6">
        <el-card shadow="never" class="stat">
          <div class="v">
            <StatusTag :ok="ov.bridge?.kafkaConnected ?? null" yes="Kafka 연결됨" no="Kafka 끊김" />
          </div>
          <div class="l">브리지 역할 {{ ov.bridge?.role ?? '-' }} · 지연 {{ ov.bridge?.lastProduceLatencyMs ?? '-' }} ms</div>
        </el-card>
      </el-col>
    </el-row>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">구성요소 상태</span></template>
      <el-row :gutter="12">
        <el-col v-for="c in ov.components" :key="c.name" :span="6" style="margin-bottom: 12px">
          <el-card shadow="never" :body-style="{ padding: '12px' }">
            <div style="display: flex; justify-content: space-between; align-items: center">
              <b>{{ c.label || c.name }}</b>
              <StatusTag :status="c.status" />
            </div>
            <div class="muted" style="margin-top: 6px">버전 {{ c.version || '-' }}</div>
            <div class="muted" style="margin-top: 2px; min-height: 18px">{{ c.detail }}</div>
          </el-card>
        </el-col>
      </el-row>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header>
        <span class="card-title">열린 경보</span>
        <el-tag style="margin-left: 8px" size="small" :type="ov.alerts.open > 0 ? 'danger' : 'success'">{{ ov.alerts.open }}건</el-tag>
        <router-link to="/alerts" style="float: right; font-size: 13px">전체 보기</router-link>
      </template>
      <el-table :data="ov.alerts.recent ?? []" size="small" empty-text="열린 경보가 없습니다">
        <el-table-column label="시각" width="170">
          <template #default="{ row }">{{ fmtTime(row.lastTs ?? row.ts) }}</template>
        </el-table-column>
        <el-table-column label="심각도" width="90">
          <template #default="{ row }"><StatusTag :status="row.severity" /></template>
        </el-table-column>
        <el-table-column prop="kind" label="종류" width="160" />
        <el-table-column prop="source" label="출처" width="180" />
        <el-table-column prop="message" label="내용" />
        <el-table-column prop="count" label="횟수" width="70" />
      </el-table>
    </el-card>
  </template>
</template>
