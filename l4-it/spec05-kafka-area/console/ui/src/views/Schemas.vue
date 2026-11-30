<script setup lang="ts">
// K9 스키마: 계약 버전별 스키마, 그룹 원본과의 동기화 상태 / 동기화 재시도
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../stores/auth'
import { fmtTime, pretty, showError } from '../util'

const auth = useAuth()
const data = ref<any>(null)
const loading = ref(false)
const syncing = ref(false)

async function load() {
  loading.value = true
  try {
    data.value = await api.get('/schemas')
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}
async function sync() {
  syncing.value = true
  try {
    const r = await api.post('/schemas/sync')
    ElMessage.success(`스키마 ${r.synced}/${r.total}개를 레지스트리에 올렸습니다`)
  } catch (e) {
    showError(e)
  } finally {
    syncing.value = false
    await load()
  }
}
onMounted(load)
</script>

<template>
  <h2 class="page-title">스키마 <span class="code">K9</span></h2>
  <template v-if="data">
    <div class="section">
      <h3>스키마 레지스트리 (사업부 복제)</h3>
      <el-descriptions :column="2" size="small" border>
        <el-descriptions-item label="계약 버전">{{ data.contractVer }}</el-descriptions-item>
        <el-descriptions-item label="레지스트리">
          <el-tag :type="data.registry.reachable ? 'success' : data.registry.configured ? 'danger' : 'info'" size="small">{{ data.registry.state }}</el-tag>
          <span v-if="data.registry.url" class="mono" style="margin-left: 8px">{{ data.registry.url }}</span>
          <span v-if="data.registry.artifactCount != null" class="hint" style="margin-left: 8px">아티팩트 {{ data.registry.artifactCount }}개</span>
        </el-descriptions-item>
        <el-descriptions-item label="그룹 원본"><span class="mono">{{ data.registry.upstream ?? '-' }}</span></el-descriptions-item>
        <el-descriptions-item label="원본 동기화">{{ data.registry.upstreamState }}</el-descriptions-item>
        <el-descriptions-item label="마지막 동기화">
          <template v-if="data.lastSync">{{ fmtTime(data.lastSync.ts) }} · {{ data.lastSync.synced }}/{{ data.lastSync.total }}개 성공</template>
          <template v-else>-</template>
        </el-descriptions-item>
        <el-descriptions-item label="">
          <el-button size="small" :loading="loading" @click="load">상태 다시 확인</el-button>
          <el-button size="small" type="primary" :disabled="!auth.can('operator') || !data.registry.configured" :loading="syncing" @click="sync">동기화 재시도</el-button>
        </el-descriptions-item>
      </el-descriptions>
      <div class="hint" style="margin-top: 8px">
        개발 환경에서 스키마 레지스트리(Apicurio)는 선택 구성요소입니다. kafka-area.yaml 의 dev.schemaRegistry: true 로 켜면 '동기화 재시도'가 아래 묶음 스키마를 레지스트리에 올립니다.
      </div>
    </div>
    <div class="section">
      <h3>계약 {{ data.contractVer }} 의 스키마 ({{ data.schemas.length }}개)</h3>
      <el-table :data="data.schemas" size="small" row-key="name">
        <el-table-column type="expand"><template #default="{ row }"><pre class="json" style="margin: 6px 48px">{{ row.format === 'json' ? pretty(row.content) : row.content }}</pre></template></el-table-column>
        <el-table-column label="이름" prop="name" min-width="200" />
        <el-table-column label="형식" prop="format" width="100" />
        <el-table-column label="쓰이는 곳" min-width="280"><template #default="{ row }"><span class="mono">{{ row.usedBy ?? '-' }}</span></template></el-table-column>
        <el-table-column label="출처" prop="source" min-width="280" />
      </el-table>
    </div>
  </template>
</template>
