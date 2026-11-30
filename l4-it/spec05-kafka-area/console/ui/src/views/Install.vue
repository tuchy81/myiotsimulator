<script setup lang="ts">
// K1 설치 점검: 클러스터 연결, 브로커 수, 설정 기준 충족 여부, 카탈로그 적용 상태 + 초기 설정 마법사
import { computed, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { fmtTime, showError } from '../util'

const check = ref<any>(null)
const loading = ref(false)
const applying = ref(false)
const applyResult = ref<any>(null)

const items = computed<any[]>(() => check.value?.items ?? [])
const groups = computed(() => {
  const m = new Map<string, any[]>()
  for (const i of items.value) m.set(i.group, [...(m.get(i.group) ?? []), i])
  return [...m.entries()].map(([name, list]) => ({ name, list }))
})
const item = (id: string) => items.value.find((i) => i.id === id)
const connected = computed(() => !!check.value?.connected && item('db')?.ok)
const criteriaOk = computed(() => items.value.filter((i) => i.group.startsWith('클러스터') && i.level === 'MUST').every((i) => i.ok))
const catalogOk = computed(() => !!item('topics')?.ok && !!item('acls')?.ok)
// 마법사 단계: 0 연결 → 1 기준 → 2 카탈로그 적용 → 3 완료
const step = computed(() => (!connected.value ? 0 : !criteriaOk.value ? 1 : !catalogOk.value ? 2 : 4))

async function load() {
  loading.value = true
  try {
    check.value = await api.get('/install/check')
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}

async function apply() {
  try {
    await ElMessageBox.confirm(
      '카탈로그(topics.yaml, acls.yaml)의 토픽과 계정·ACL 을 클러스터에 만듭니다. 이미 있는 것은 그대로 두고, 파티션 증가는 하지 않습니다.',
      '카탈로그 적용',
      { confirmButtonText: '적용', cancelButtonText: '취소', type: 'info' },
    )
  } catch {
    return
  }
  applying.value = true
  try {
    const r = await api.post('/install/apply')
    applyResult.value = r
    check.value = r.check
    ElMessage.success(`토픽 ${r.topics.applied}건, ACL ${r.acls.createdCount}건을 적용했습니다`)
  } catch (e) {
    showError(e)
  } finally {
    applying.value = false
  }
}

onMounted(load)
</script>

<template>
  <h2 class="page-title">설치 점검 <span class="code">K1 · 초기 설정 마법사</span></h2>

  <div class="section">
    <el-steps :active="step" finish-status="success" align-center>
      <el-step title="연결 점검" description="Kafka(mTLS), 콘솔 DB" />
      <el-step title="클러스터 기준" description="복제, TLS, 인가, 자동 생성 끔" />
      <el-step title="카탈로그 적용" description="토픽, 계정·ACL" />
      <el-step title="완료" description="차이 0건" />
    </el-steps>
    <div style="margin-top: 16px; display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
      <el-button :loading="loading" @click="load">다시 점검</el-button>
      <el-button type="primary" :disabled="!connected || catalogOk" :loading="applying" @click="apply">카탈로그 적용</el-button>
      <span v-if="step === 0" class="hint">Kafka 또는 DB 에 연결하지 못했습니다. 아래 '연결' 항목을 확인하세요.</span>
      <span v-else-if="step === 1" class="hint">클러스터 설정이 기준과 다릅니다. kafka-area.yaml 과 설치 구성을 확인하세요. (카탈로그 적용은 할 수 있습니다)</span>
      <span v-else-if="step === 2" class="hint">카탈로그를 적용하면 설치가 끝납니다.</span>
      <el-tag v-else type="success">설치 완료 — 카탈로그와 클러스터가 같습니다</el-tag>
      <span class="hint" style="margin-left: auto">점검 시각 {{ fmtTime(check?.checkedAt) }}</span>
    </div>
  </div>

  <div v-if="check" class="section">
    <h3>설치 설정 (kafka-area.yaml)</h3>
    <el-descriptions :column="4" size="small" border>
      <el-descriptions-item label="사업부">{{ check.area.division }}</el-descriptions-item>
      <el-descriptions-item label="부트스트랩"><span class="mono">{{ check.area.bootstrap }}</span></el-descriptions-item>
      <el-descriptions-item label="컨트롤러 / 브로커">{{ check.area.controllers }} / {{ check.area.brokers }}</el-descriptions-item>
      <el-descriptions-item label="복제 / min.insync">{{ check.area.replicationFactor }} / {{ check.area.minInsyncReplicas }}</el-descriptions-item>
      <el-descriptions-item label="인증">{{ check.area.authMode }}</el-descriptions-item>
      <el-descriptions-item label="계약 버전">{{ check.area.contractVer }}</el-descriptions-item>
      <el-descriptions-item label="카탈로그 위치"><span class="mono">{{ check.area.catalogSource }}</span></el-descriptions-item>
      <el-descriptions-item label="개발 덧씌움">{{ check.area.overlays.length ? check.area.overlays.join(', ') : '없음' }}</el-descriptions-item>
    </el-descriptions>
  </div>

  <div v-for="g in groups" :key="g.name" class="section">
    <h3>{{ g.name }}</h3>
    <el-table :data="g.list" size="small" :show-header="true">
      <el-table-column label="결과" width="90">
        <template #default="{ row }">
          <el-tag v-if="row.ok" type="success" size="small">충족</el-tag>
          <el-tag v-else :type="row.level === 'MUST' ? 'danger' : 'warning'" size="small">{{ row.level === 'MUST' ? '미충족' : '권고' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="수준" prop="level" width="80" />
      <el-table-column label="항목" prop="title" min-width="260" />
      <el-table-column label="기준" min-width="160"><template #default="{ row }"><span class="mono">{{ row.expected ?? '-' }}</span></template></el-table-column>
      <el-table-column label="실제" min-width="220"><template #default="{ row }"><span class="mono">{{ row.actual ?? '-' }}</span></template></el-table-column>
      <el-table-column label="안내" min-width="240"><template #default="{ row }"><span class="hint">{{ row.hint }}</span></template></el-table-column>
    </el-table>
  </div>

  <div v-if="applyResult" class="section">
    <h3>방금 적용한 내용</h3>
    <el-table :data="applyResult.topics.results" size="small" max-height="300">
      <el-table-column label="토픽" prop="topic" min-width="260" />
      <el-table-column label="종류" prop="kind" width="170" />
      <el-table-column label="결과" prop="status" width="130" />
      <el-table-column label="설명" prop="detail" min-width="240" />
    </el-table>
    <div class="hint" style="margin-top: 8px">ACL 생성 {{ applyResult.acls.createdCount }}건</div>
  </div>
</template>
