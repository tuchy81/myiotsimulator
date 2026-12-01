<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { KafkaPackage, License, WizardState } from '../types'
import { act, errMsg, fmtTime, readFileText, usePolling } from '../util'

const auth = useAuth()
const wiz = ref<WizardState | null>(null)
const pkg = ref<KafkaPackage | null>(null)
const busy = ref('')
const pkgText = ref('')
const license = ref<License | null>(null)

const { error, refresh } = usePolling(async () => {
  const [w, p, l] = await Promise.all([
    api.get<WizardState>('/wizard'), api.get<KafkaPackage>('/kafka/package'), api.get<License>('/broker/license').catch(() => null),
  ])
  wiz.value = w
  pkg.value = p
  license.value = l
})

const steps = computed(() => [...(wiz.value?.steps ?? [])].sort((a, b) => a.order - b.order))
const STEP_STATUS: Record<string, 'wait' | 'process' | 'finish' | 'error' | 'success'> = {
  PASS: 'success', WARN: 'finish', FAIL: 'error', RUNNING: 'process', PENDING: 'wait',
}

async function run(key: string, path: string) {
  busy.value = key
  const r = await act(() => api.post<WizardState>(path))
  busy.value = ''
  if (r) {
    wiz.value = r
    const failed = r.steps.find((s) => s.status === 'FAIL')
    if (failed) ElMessage.warning(`실패한 단계가 있습니다: ${failed.title}`)
    else ElMessage.success('실행을 마쳤습니다')
  }
  refresh()
}

async function onFile(file: File) {
  try {
    pkgText.value = await readFileText(file)
  } catch (e) {
    ElMessage.error(errMsg(e))
  }
  return false
}

async function uploadPackage() {
  let body: unknown
  try {
    body = JSON.parse(pkgText.value)
  } catch (e) {
    ElMessage.error('JSON 형식이 아닙니다: ' + errMsg(e))
    return
  }
  busy.value = 'pkg'
  const r = await act(() => api.post<KafkaPackage>('/kafka/package', body), '접속 패키지를 등록했습니다')
  busy.value = ''
  if (r) {
    pkg.value = r
    pkgText.value = ''
  }
}
</script>

<template>
  <PageHead title="D1 설치 점검" :error="error">
    <el-button :disabled="!auth.can('admin') || !!busy" :loading="busy === 'pre'" @click="run('pre', '/preflight/run')">사전 점검</el-button>
    <el-button :disabled="!auth.can('admin') || !!busy" :loading="busy === 'post'" @click="run('post', '/postflight/run')">사후 점검</el-button>
    <el-button type="primary" :disabled="!auth.can('admin') || !!busy" :loading="busy === 'all'" @click="run('all', '/wizard/run')">
      전체 실행(실패 단계부터)
    </el-button>
  </PageHead>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">초기 설정 마법사</span></template>
    <el-steps align-center style="margin-bottom: 16px">
      <el-step v-for="s in steps" :key="s.step" :title="s.title" :status="STEP_STATUS[s.status] ?? 'wait'" />
    </el-steps>
    <el-table :data="steps" row-key="step" size="small" border>
      <el-table-column type="expand">
        <template #default="{ row }">
          <div style="padding: 4px 48px">
            <el-table :data="row.checks ?? []" size="small" empty-text="점검 항목 없음">
              <el-table-column prop="name" label="점검 항목" width="280" />
              <el-table-column label="결과" width="90">
                <template #default="{ row: c }"><StatusTag :status="c.status" /></template>
              </el-table-column>
              <el-table-column prop="detail" label="원인·상세" />
            </el-table>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="order" label="#" width="50" />
      <el-table-column prop="title" label="단계" width="160" />
      <el-table-column label="결과" width="90">
        <template #default="{ row }"><StatusTag :status="row.status" /></template>
      </el-table-column>
      <el-table-column prop="detail" label="원인·상세" min-width="240" />
      <el-table-column label="실행 시각" width="170">
        <template #default="{ row }">{{ fmtTime(row.ranAt) }}</template>
      </el-table-column>
      <el-table-column prop="ranBy" label="실행자" width="100" />
      <el-table-column label="" width="100">
        <template #default="{ row }">
          <el-button size="small" :disabled="!auth.can('admin') || !!busy" :loading="busy === row.step" @click="run(row.step, `/wizard/steps/${row.step}/run`)">
            재실행
          </el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header>
      <span class="card-title">3단계 Kafka 연결 — 접속 패키지</span>
      <StatusTag style="margin-left: 8px" :ok="pkg?.present ?? null" yes="등록됨" no="없음" />
    </template>
    <el-descriptions v-if="pkg?.present && pkg.package" :column="3" size="small" border style="margin-bottom: 12px">
      <el-descriptions-item label="사이트">{{ pkg.package.site ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="부트스트랩">{{ pkg.package.bootstrapServers ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="주체(principal)">{{ pkg.package.principal ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="인증">{{ pkg.package.auth ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="계약 버전">{{ pkg.package.contractVer ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="등록">{{ fmtTime(pkg.importedAt) }} · {{ pkg.importedBy ?? '-' }}</el-descriptions-item>
      <el-descriptions-item label="쓰기 토픽" :span="3">{{ (pkg.package.topics?.write ?? []).join(', ') || '-' }}</el-descriptions-item>
      <el-descriptions-item label="읽기 토픽" :span="3">{{ (pkg.package.topics?.read ?? []).join(', ') || '-' }}</el-descriptions-item>
    </el-descriptions>
    <div class="toolbar">
      <el-upload :show-file-list="false" accept=".json,application/json" :before-upload="onFile" :disabled="!auth.can('admin')">
        <el-button :disabled="!auth.can('admin')">JSON 파일 선택</el-button>
      </el-upload>
      <span class="muted">Kafka 콘솔이 내보낸 접속 패키지(JSON)를 고르거나 아래에 붙여 넣으세요.</span>
    </div>
    <el-input v-model="pkgText" type="textarea" :rows="6" placeholder='{ "site": "...", "bootstrapServers": "...", ... }' :disabled="!auth.can('admin')" class="mono" />
    <div class="toolbar" style="margin-top: 8px">
      <el-button type="primary" :disabled="!auth.can('admin') || !pkgText.trim()" :loading="busy === 'pkg'" @click="uploadPackage">접속 패키지 등록</el-button>
      <el-button :disabled="!auth.can('admin') || !!busy" :loading="busy === 'kafka'" @click="run('kafka', '/wizard/steps/kafka/run')">Kafka 연결 단계 재실행</el-button>
    </div>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">구성요소 버전</span></template>
    <el-table :data="wiz?.versions ?? []" size="small" border style="max-width: 560px">
      <el-table-column prop="component" label="구성요소" />
      <el-table-column prop="version" label="버전" />
    </el-table>
    <div style="margin-top: 10px">
      브로커 라이선스 만료일:
      <template v-if="license?.expiryAt">
        <b>{{ fmtTime(license.expiryAt).slice(0, 10) }}</b>
        <el-tag size="small" :type="license.expiryAlarm ? 'danger' : 'success'" style="margin-left: 6px">{{ license.daysLeft }}일 남음</el-tag>
        <span class="muted" style="margin-left: 6px">{{ license.editionLabel }}{{ license.source ? ' · ' + license.source : '' }}</span>
      </template>
      <template v-else><b>{{ license ? '해당 없음' : '-' }}</b> <span class="muted">{{ license?.editionLabel ?? '' }}</span></template>
    </div>
  </el-card>
</template>
