<script setup lang="ts">
// K2 대시보드: 브로커 상태, 복제 부족 파티션, 디스크, 초당 유입, 랙 상위 5개, 경보
import { onMounted, onUnmounted, ref } from 'vue'
import { api } from '../api'
import { fmtAgo, fmtBytes, fmtNum, fmtSeconds, fmtTime } from '../util'

const o = ref<any>(null)
const error = ref('')
let timer: number | undefined

async function load() {
  try {
    o.value = await api.get('/overview')
    error.value = ''
  } catch (e: any) {
    error.value = e.message
  }
}
const siteTag = (s: string) => ({ RECEIVING: 'success', WAITING: 'info', SILENT: 'warning', STOPPED: 'danger' } as Record<string, string>)[s] || 'info'

onMounted(() => {
  load()
  timer = window.setInterval(load, 10000)
})
onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <h2 class="page-title">대시보드 <span class="code">K2 · 10초마다 갱신</span></h2>
  <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom: 12px" />
  <template v-if="o">
    <el-alert v-if="!o.cluster.ok" type="error" :closable="false" style="margin-bottom: 12px" :title="'클러스터에 연결할 수 없습니다: ' + o.cluster.error" />
    <div class="cards">
      <div class="stat" :class="o.cluster.brokersDown > 0 || !o.cluster.ok ? 'crit' : 'good'">
        <div class="label">브로커</div>
        <div class="value">{{ o.cluster.brokers.length }} / {{ o.cluster.expectedBrokers }}</div>
        <div class="sub">컨트롤러 {{ o.cluster.controllerId ?? '-' }} · 중단 {{ o.cluster.brokersDown }}대</div>
      </div>
      <div class="stat" :class="o.cluster.underReplicatedPartitions > 0 ? 'crit' : 'good'">
        <div class="label">복제 부족 파티션</div>
        <div class="value">{{ o.cluster.underReplicatedPartitions }}</div>
        <div class="sub">전체 {{ fmtNum(o.cluster.partitions) }}개 · 오프라인 {{ o.cluster.offlinePartitions }}</div>
      </div>
      <div class="stat">
        <div class="label">초당 유입 (iiot.raw.*)</div>
        <div class="value">{{ o.inflow.recordsPerSec ?? '-' }} <span style="font-size: 13px">건/초</span></div>
        <div class="sub">{{ o.inflow.bytesPerSec != null ? fmtBytes(o.inflow.bytesPerSec) + '/초 (디스크 증가분)' : '표본 수집 중' }}</div>
      </div>
      <div class="stat" :class="o.drift.topics + o.drift.acls + Math.max(0, o.drift.cluster ?? 0) > 0 ? 'warn' : 'good'">
        <div class="label">카탈로그 차이</div>
        <div class="value">{{ o.drift.topics < 0 ? '-' : o.drift.topics + o.drift.acls + Math.max(0, o.drift.cluster ?? 0) }}</div>
        <div class="sub">토픽 {{ o.drift.topics < 0 ? '-' : o.drift.topics }} · ACL {{ o.drift.acls < 0 ? '-' : o.drift.acls }} · 클러스터 기준 {{ (o.drift.cluster ?? -1) < 0 ? '-' : o.drift.cluster }}</div>
      </div>
      <div class="stat" :class="o.alerts.length > 0 ? 'warn' : 'good'">
        <div class="label">경보</div>
        <div class="value">{{ o.alerts.length }}</div>
        <div class="sub">평가 {{ o.drift.evaluatedAt ? fmtAgo(o.drift.evaluatedAt) : '-' }}</div>
      </div>
      <div class="stat">
        <div class="label">사이트</div>
        <div class="value">{{ o.sites.receiving }} / {{ o.sites.total }}</div>
        <div class="sub">수신 중 {{ o.sites.receiving }} · 대기 {{ o.sites.waiting }} · 무수신 {{ o.sites.silent }} · 중지 {{ o.sites.stopped }}</div>
      </div>
    </div>

    <div class="grid2">
      <div class="section">
        <h3>브로커와 디스크</h3>
        <el-table :data="o.cluster.brokers" size="small" empty-text="브로커 정보 없음">
          <el-table-column label="ID" prop="id" width="60" />
          <el-table-column label="주소" min-width="210"><template #default="{ row }"><span class="mono">{{ row.host }}:{{ row.port }}</span></template></el-table-column>
          <el-table-column label="역할" width="100"><template #default="{ row }"><el-tag v-if="row.controller" size="small">컨트롤러</el-tag></template></el-table-column>
          <el-table-column label="로그 크기" width="110"><template #default="{ row }">{{ fmtBytes(row.logBytes) }}</template></el-table-column>
          <el-table-column label="디스크 사용률 (경보 70%)" min-width="180">
            <template #default="{ row }">
              <el-progress v-if="row.diskUsedPct != null" :percentage="row.diskUsedPct" :status="row.diskUsedPct > 70 ? 'exception' : undefined" />
              <span v-else class="hint">알 수 없음</span>
            </template>
          </el-table-column>
        </el-table>
        <div v-if="o.cluster.underReplicatedList.length" class="hint" style="margin-top: 8px">
          복제 부족: <span class="mono">{{ o.cluster.underReplicatedList.join(', ') }}</span>
        </div>
      </div>
      <div class="section">
        <h3>컨슈머 랙 상위 5개</h3>
        <el-table :data="o.lagTop" size="small" empty-text="컨슈머 그룹이 없습니다">
          <el-table-column label="그룹" prop="groupId" min-width="180" />
          <el-table-column label="상태" prop="state" width="110" />
          <el-table-column label="랙 (건)" width="110"><template #default="{ row }">{{ fmtNum(row.totalLag) }}</template></el-table-column>
          <el-table-column label="랙 (초, 경보 60초)" width="150">
            <template #default="{ row }"><span :style="{ color: row.lagSeconds > 60 ? '#f56c6c' : '' }">{{ fmtSeconds(row.lagSeconds) }}</span></template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <div class="grid2">
      <div class="section">
        <h3>경보</h3>
        <el-table :data="o.alerts" size="small" empty-text="발생 중인 경보가 없습니다">
          <el-table-column label="등급" width="80"><template #default="{ row }"><el-tag :type="row.severity === 'CRIT' ? 'danger' : 'warning'" size="small">{{ row.severity }}</el-tag></template></el-table-column>
          <el-table-column label="내용" prop="message" min-width="280" />
          <el-table-column label="발생" width="160"><template #default="{ row }">{{ fmtTime(row.first_at) }}</template></el-table-column>
        </el-table>
      </div>
      <div class="section">
        <h3>사이트</h3>
        <el-table :data="o.sites.list" size="small" empty-text="등록된 사이트가 없습니다">
          <el-table-column label="사이트" prop="site" />
          <el-table-column label="상태" width="110"><template #default="{ row }"><el-tag :type="siteTag(row.status)" size="small">{{ row.statusLabel }}</el-tag></template></el-table-column>
          <el-table-column label="마지막 수신"><template #default="{ row }">{{ row.lastReceivedAt ? fmtTime(row.lastReceivedAt) + ' (' + fmtAgo(row.lastReceivedAt) + ')' : '-' }}</template></el-table-column>
          <el-table-column label="유입 (건/초)" width="120">
            <template #default="{ row }">{{ o.inflow.bySite.find((x: any) => x.site === row.site)?.recordsPerSec ?? '-' }}</template>
          </el-table-column>
        </el-table>
      </div>
    </div>
  </template>
</template>
