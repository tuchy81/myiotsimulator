<script setup lang="ts">
import { ref } from 'vue'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { DeployView } from '../types'
import { act, fmtTime, usePolling } from '../util'

const auth = useAuth()
const d = ref<DeployView | null>(null)
const busy = ref(false)
const { error } = usePolling(async () => {
  d.value = await api.get<DeployView>('/deploy')
})
async function sync() {
  busy.value = true
  const r = await act(() => api.post<DeployView>('/deploy/sync'), '미러 상태를 다시 확인했습니다')
  busy.value = false
  if (r) d.value = r
}
</script>

<template>
  <PageHead title="D8 배포" :error="error">
    <el-button type="primary" :disabled="!auth.can('operator')" :loading="busy" @click="sync">복제 재시도</el-button>
  </PageHead>
  <template v-if="d">
    <el-card class="card" shadow="never">
      <template #header><span class="card-title">Harbor 미러</span></template>
      <el-descriptions :column="2" size="small" border>
        <el-descriptions-item label="미러 상태"><StatusTag :ok="d.registry.reachable" yes="연결됨" no="연결 안 됨" /> <span class="muted">{{ d.registry.message }}</span></el-descriptions-item>
        <el-descriptions-item label="상위 저장소">{{ d.upstream || '-' }}</el-descriptions-item>
        <el-descriptions-item label="미러 URL"><span class="mono">{{ d.registry.url }}</span></el-descriptions-item>
        <el-descriptions-item label="참조 호스트"><span class="mono">{{ d.registry.refHost }}</span></el-descriptions-item>
      </el-descriptions>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">링 태그 → 리비전</span></template>
      <el-table :data="d.rings ?? []" size="small" border empty-text="링 태그 없음">
        <el-table-column prop="tag" label="링 태그" width="120" />
        <el-table-column prop="version" label="버전" width="140" />
        <el-table-column label="다이제스트"><template #default="{ row }"><span class="mono">{{ row.digest || '(미러에 없음)' }}</span></template></el-table-column>
        <el-table-column label="서명" width="100"><template #default="{ row }"><StatusTag :ok="row.signed" yes="서명됨" no="서명 없음" /></template></el-table-column>
      </el-table>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">엣지 설정 아티팩트</span></template>
      <el-table :data="d.edgeConfigs ?? []" size="small" border empty-text="게시된 엣지 설정 없음">
        <el-table-column prop="edgeNodeId" label="엣지" width="180" />
        <el-table-column label="다이제스트"><template #default="{ row }"><span class="mono">{{ row.digest }}</span></template></el-table-column>
        <el-table-column label="서명" width="100"><template #default="{ row }"><StatusTag :ok="row.signed" yes="서명됨" no="서명 없음" /></template></el-table-column>
        <el-table-column label="게시 시각" width="170"><template #default="{ row }">{{ fmtTime(row.publishedAt) }}</template></el-table-column>
      </el-table>
    </el-card>

    <el-card class="card" shadow="never">
      <template #header><span class="card-title">엣지별 적용 리비전</span></template>
      <el-table :data="d.edges ?? []" size="small" border empty-text="엣지 없음">
        <el-table-column prop="edgeNodeId" label="엣지" width="180" />
        <el-table-column label="온라인" width="90"><template #default="{ row }"><StatusTag :ok="row.online" yes="온라인" no="오프라인" /></template></el-table-column>
        <el-table-column prop="ring" label="링" width="100" />
        <el-table-column label="배포 리비전 (deployRev)"><template #default="{ row }"><span class="mono">{{ row.deployRev || '-' }}</span></template></el-table-column>
        <el-table-column label="설정 리비전 (configRev)"><template #default="{ row }"><span class="mono">{{ row.configRev || '-' }}</span></template></el-table-column>
      </el-table>
    </el-card>
  </template>
</template>
