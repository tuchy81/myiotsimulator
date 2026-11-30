<script setup lang="ts">
// K5 계정·ACL: 주체별 권한, 카탈로그와의 차이 / 차이 적용, 인증서 교체 안내
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { aclResource, showError } from '../util'

const view = ref<any>(null)
const loading = ref(false)
const applying = ref(false)
const removeExtra = ref(false)

async function load() {
  loading.value = true
  try {
    view.value = await api.get('/acls')
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}

async function apply() {
  const missing = view.value.drift.filter((d: any) => d.kind === 'MISSING').length
  const extra = view.value.drift.filter((d: any) => d.kind === 'EXTRA').length
  try {
    await ElMessageBox.confirm(
      `없는 ACL ${missing}건을 만듭니다.` + (removeExtra.value ? ` 카탈로그 밖 ACL ${extra}건을 지웁니다.` : ' 카탈로그 밖 ACL 은 그대로 둡니다.'),
      'ACL 차이 적용',
      { confirmButtonText: '적용', cancelButtonText: '취소', type: removeExtra.value ? 'warning' : 'info' },
    )
  } catch {
    return
  }
  applying.value = true
  try {
    const r = await api.post('/acls/apply', { removeExtra: removeExtra.value })
    ElMessage.success(`생성 ${r.createdCount}건, 삭제 ${r.deletedCount}건`)
    await load()
  } catch (e) {
    showError(e)
  } finally {
    applying.value = false
  }
}
const statusTag = (s: string) => ({ OK: 'success', MISSING: 'danger', EXTRA: 'warning' } as Record<string, string>)[s]
const statusLabel = (s: string) => ({ OK: '적용됨', MISSING: '없음', EXTRA: '카탈로그 밖' } as Record<string, string>)[s]

onMounted(load)
</script>

<template>
  <h2 class="page-title">계정·ACL <span class="code">K5 · 주체 이름 = 인증서 CN, 기본 거부</span></h2>
  <div class="toolbar">
    <el-tag v-if="view" :type="view.driftCount ? 'warning' : 'success'" size="large">차이 {{ view.driftCount }}건</el-tag>
    <span v-if="view" class="hint">카탈로그 <span class="mono">{{ view.source }}</span> · 개발 덧씌움 {{ view.overlays.length ? view.overlays.join(', ') : '없음' }} · super user {{ view.superUsers.join(', ') }}</span>
    <span class="spacer" />
    <el-checkbox v-model="removeExtra">카탈로그 밖 ACL 삭제</el-checkbox>
    <el-button :loading="loading" @click="load">새로 고침</el-button>
    <el-button type="primary" :disabled="!view || !view.driftCount" :loading="applying" @click="apply">차이 적용</el-button>
  </div>

  <template v-if="view">
    <el-alert v-if="view.productionViolations.length" type="error" :closable="false" title="운영 카탈로그 규칙 위반 (S5-12)" style="margin-bottom: 12px">
      <div v-for="(v, i) in view.productionViolations" :key="i">{{ v }}</div>
    </el-alert>
    <el-alert v-else type="success" :closable="false" style="margin-bottom: 12px"
      title="운영 카탈로그(acls.yaml) 규칙 통과: dev-test 계정 없음, iiot.cmd.request.* 쓰기는 c10-command 만, kafka-console 은 쓰기 권한 없음" />
    <el-alert v-if="view.overlays.length" type="warning" :closable="false" style="margin-bottom: 12px" title="개발 덧씌움이 적용 대상에 들어 있습니다">
      <div>개발 환경 전용 계정과 넓힌 권한이 함께 적용됩니다. 운영 설치에서는 덧씌움을 쓰지 않습니다.</div>
      <div v-for="(v, i) in view.effectiveViolations" :key="i" class="hint">· {{ v }}</div>
    </el-alert>

    <div class="section">
      <h3>주체별 권한</h3>
      <el-collapse>
        <el-collapse-item v-for="p in view.principals" :key="p.name" :name="p.name">
          <template #title>
            <span class="mono" style="font-size: 13px">User:{{ p.name }}</span>
            <el-tag v-if="!p.inCatalog" type="warning" size="small" style="margin-left: 8px">카탈로그 밖</el-tag>
            <el-tag v-else-if="p.devOnly" type="warning" size="small" style="margin-left: 8px">개발 전용</el-tag>
            <el-tag v-if="p.missing" type="danger" size="small" style="margin-left: 8px">없음 {{ p.missing }}</el-tag>
            <el-tag v-if="p.extra" type="warning" size="small" style="margin-left: 8px">카탈로그 밖 {{ p.extra }}</el-tag>
            <span class="hint" style="margin-left: 8px">{{ p.rules.length }}건</span>
          </template>
          <el-table :data="p.rules" size="small">
            <el-table-column label="대상" min-width="300"><template #default="{ row }"><span class="mono">{{ aclResource(row.rule) }}</span></template></el-table-column>
            <el-table-column label="일치" width="110"><template #default="{ row }">{{ row.rule.patternType === 'PREFIXED' ? '접두어' : '정확히' }}</template></el-table-column>
            <el-table-column label="동작" width="180"><template #default="{ row }">{{ row.rule.operation }}</template></el-table-column>
            <el-table-column label="허용" width="90"><template #default="{ row }">{{ row.rule.permission }}</template></el-table-column>
            <el-table-column label="상태" width="130"><template #default="{ row }"><el-tag :type="statusTag(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag></template></el-table-column>
          </el-table>
        </el-collapse-item>
      </el-collapse>
    </div>

    <div class="section">
      <h3>인증서 교체 안내</h3>
      <div>{{ view.certRotationGuide }}</div>
    </div>
  </template>
</template>
