<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api'
import { useAuth } from '../auth'
import EdgeConfigEditor from '../components/EdgeConfigEditor.vue'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { EdgeDetail, EdgeRow, IssuedToken } from '../types'
import { act, confirm, copyText, downloadText, fmtTime, shortDigest, usePolling } from '../util'

const auth = useAuth()
const edges = ref<EdgeRow[]>([])
const { error, refresh } = usePolling(async () => {
  edges.value = await api.get<EdgeRow[]>('/edges')
})
const path = (edge: string) => `/edges/${encodeURIComponent(edge)}`

// 등록 / 수정
const form = reactive({ open: false, edit: false, edgeNodeId: '', ring: 'ring-25', org: '', description: '', status: 'REGISTERED', busy: false })
function openCreate() {
  Object.assign(form, { open: true, edit: false, edgeNodeId: '', ring: 'ring-25', org: '', description: '', status: 'REGISTERED' })
}
function openEdit(row: EdgeRow) {
  Object.assign(form, { open: true, edit: true, edgeNodeId: row.edgeNodeId, ring: row.ring, org: row.org, description: row.description, status: row.status })
}
async function submitForm() {
  form.busy = true
  const { edgeNodeId, ring, org, description, status } = form
  const r = form.edit
    ? await act(() => api.put<EdgeRow>(path(edgeNodeId), { ring, org, description, status }), '수정했습니다')
    : await act(() => api.post<EdgeRow>('/edges', { edgeNodeId: edgeNodeId.trim(), ring, org, description }), '엣지를 등록했습니다')
  form.busy = false
  if (r) {
    form.open = false
    refresh()
  }
}
async function remove(row: EdgeRow) {
  if (!(await confirm(`${row.edgeNodeId} 등록을 삭제할까요? 토큰과 설정도 함께 지워집니다.`))) return
  await act(() => api.del(path(row.edgeNodeId)), '삭제했습니다')
  refresh()
}

// 토큰 발급 (한 번만 표시)
const issued = reactive({ open: false, edge: '', token: '', expiresAt: null as number | null })
async function issueToken(row: EdgeRow) {
  if (row.tokenStatus === 'ACTIVE' && !(await confirm(`${row.edgeNodeId}에는 아직 유효한 토큰이 있습니다. 새로 발급할까요?`))) return
  const r = await act(() => api.post<IssuedToken>(path(row.edgeNodeId) + '/tokens'))
  if (r) {
    Object.assign(issued, { open: true, edge: row.edgeNodeId, token: r.token, expiresAt: r.expiresAt })
    refresh()
  }
}
function closeIssued() {
  issued.token = ''
}

// 토큰·게시 이력
const hist = reactive({ open: false, edge: '', detail: null as EdgeDetail | null })
async function loadHist() {
  const d = await act(() => api.get<EdgeDetail>(path(hist.edge)))
  if (d) hist.detail = d
}
function openHist(row: EdgeRow) {
  Object.assign(hist, { open: true, edge: row.edgeNodeId, detail: null })
  loadHist()
}
async function revokeToken(id: number | string) {
  if (!(await confirm('이 토큰을 무효화할까요?'))) return
  await act(() => api.del(`${path(hist.edge)}/tokens/${encodeURIComponent(String(id))}`), '토큰을 무효화했습니다')
  loadHist()
  refresh()
}

// 설정 편집
const cfg = reactive({ open: false, edge: '' })
const editor = ref<{ dirty: boolean } | null>(null)
function openConfig(row: EdgeRow) {
  Object.assign(cfg, { open: true, edge: row.edgeNodeId })
}
async function beforeCloseConfig(done: () => void) {
  if (!editor.value?.dirty || (await confirm('저장하지 않은 변경이 있습니다. 닫을까요?'))) done()
}

async function exportRegistry() {
  const data = await act(() => api.get<unknown>('/registry/export'))
  if (data) downloadText(`site-registry-${auth.site || 'export'}.json`, JSON.stringify(data, null, 2))
}
</script>

<template>
  <PageHead title="D4 엣지 온보딩" :error="error">
    <el-button :disabled="!auth.can('operator')" @click="exportRegistry">등록 정보 내보내기(JSON)</el-button>
    <el-button type="primary" :disabled="!auth.can('operator')" @click="openCreate">엣지 등록</el-button>
  </PageHead>

  <el-card shadow="never">
    <el-table :data="edges" size="small" border empty-text="등록된 엣지가 없습니다">
      <el-table-column prop="edgeNodeId" label="엣지" min-width="150" />
      <el-table-column prop="ring" label="링" width="90" />
      <el-table-column prop="org" label="담당 조직" width="110" />
      <el-table-column label="등록 상태" width="110">
        <template #default="{ row }"><StatusTag :status="row.status" /></template>
      </el-table-column>
      <el-table-column label="토큰" width="90">
        <template #default="{ row }"><StatusTag :status="row.tokenStatus" /></template>
      </el-table-column>
      <el-table-column label="설정" width="150">
        <template #default="{ row }">
          <span v-if="!row.configUpdatedAt" class="muted">없음</span>
          <template v-else>
            <StatusTag :ok="row.configValid" yes="유효" no="오류" />
            <div class="muted">{{ fmtTime(row.configUpdatedAt) }}</div>
          </template>
        </template>
      </el-table-column>
      <el-table-column label="게시" min-width="170">
        <template #default="{ row }">
          <span v-if="!row.publishedDigest" class="muted">미게시</span>
          <template v-else>
            <span class="mono" :title="row.publishedDigest">{{ shortDigest(row.publishedDigest) }}</span>
            <el-tag v-if="row.configUpdatedAt && row.publishedAt && row.configUpdatedAt > row.publishedAt" size="small" type="warning" style="margin-left: 4px">게시 후 변경</el-tag>
            <div class="muted">{{ fmtTime(row.publishedAt) }}</div>
          </template>
        </template>
      </el-table-column>
      <el-table-column label="등록" width="170">
        <template #default="{ row }">{{ fmtTime(row.registeredAt) }}<div class="muted">{{ row.registeredBy }}</div></template>
      </el-table-column>
      <el-table-column label="동작" width="330">
        <template #default="{ row }">
          <div class="actions">
            <el-button size="small" :disabled="!auth.can('operator')" @click="issueToken(row)">토큰 발급</el-button>
            <el-button size="small" type="primary" plain @click="openConfig(row)">설정 편집</el-button>
            <el-button size="small" @click="openHist(row)">이력</el-button>
            <el-button size="small" :disabled="!auth.can('operator')" @click="openEdit(row)">수정</el-button>
            <el-button size="small" type="danger" plain :disabled="!auth.can('admin')" @click="remove(row)">삭제</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-dialog v-model="form.open" :title="form.edit ? '엣지 수정' : '엣지 등록'" width="480px">
    <el-form label-width="110px">
      <el-form-item label="edge_node_id" required>
        <el-input v-model="form.edgeNodeId" :disabled="form.edit" placeholder="예: WELD-EDGE-012" />
      </el-form-item>
      <el-form-item label="링">
        <el-select v-model="form.ring" filterable allow-create default-first-option>
          <el-option v-for="r in ['ring-5', 'ring-25', 'ring-100', 'ring-cmd']" :key="r" :label="r" :value="r" />
        </el-select>
      </el-form-item>
      <el-form-item label="담당 조직"><el-input v-model="form.org" /></el-form-item>
      <el-form-item label="설명"><el-input v-model="form.description" /></el-form-item>
      <el-form-item v-if="form.edit" label="상태">
        <el-select v-model="form.status">
          <el-option v-for="s in ['REGISTERED', 'ENROLLED', 'DISABLED']" :key="s" :label="s" :value="s" />
        </el-select>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="form.open = false">취소</el-button>
      <el-button type="primary" :loading="form.busy" :disabled="!form.edgeNodeId.trim()" @click="submitForm">{{ form.edit ? '저장' : '등록' }}</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="issued.open" :title="`등록 토큰 — ${issued.edge}`" width="560px" :close-on-click-modal="false" @closed="closeIssued">
    <el-alert type="warning" :closable="false" show-icon title="이 토큰은 지금 한 번만 표시됩니다" description="창을 닫으면 다시 볼 수 없습니다 (해시만 저장). 1회용이며 만료 전에 엣지 등록에 사용하세요." style="margin-bottom: 12px" />
    <el-input :model-value="issued.token" readonly class="mono">
      <template #append><el-button @click="copyText(issued.token)">복사</el-button></template>
    </el-input>
    <div class="muted" style="margin-top: 8px">만료: {{ fmtTime(issued.expiresAt) }}</div>
    <template #footer><el-button type="primary" @click="issued.open = false">확인하고 닫기</el-button></template>
  </el-dialog>

  <el-dialog v-model="hist.open" :title="`토큰·설정 번들 이력 — ${hist.edge}`" width="860px">
    <h4 style="margin-top: 0">토큰</h4>
    <el-table :data="hist.detail?.tokens ?? []" size="small" border empty-text="토큰 없음">
      <el-table-column prop="id" label="ID" width="80" show-overflow-tooltip />
      <el-table-column label="상태" width="90"><template #default="{ row }"><StatusTag :status="row.status" /></template></el-table-column>
      <el-table-column label="발급" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column prop="createdBy" label="발급자" width="90" />
      <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.expiresAt) }}</template></el-table-column>
      <el-table-column label="사용" width="170"><template #default="{ row }">{{ fmtTime(row.usedAt) }}</template></el-table-column>
      <el-table-column label="" width="90">
        <template #default="{ row }">
          <el-button v-if="row.status === 'ACTIVE'" size="small" type="danger" link :disabled="!auth.can('operator')" @click="revokeToken(row.id)">무효화</el-button>
        </template>
      </el-table-column>
    </el-table>
    <h4>설정 번들 게시 이력</h4>
    <el-table :data="hist.detail?.publishes ?? []" size="small" border empty-text="게시 이력 없음">
      <el-table-column label="게시 시각" width="170"><template #default="{ row }">{{ fmtTime(row.publishedAt) }}</template></el-table-column>
      <el-table-column prop="publishedBy" label="게시자" width="90" />
      <el-table-column prop="digest" label="다이제스트" min-width="180" show-overflow-tooltip />
      <el-table-column prop="reference" label="참조" min-width="200" show-overflow-tooltip />
      <el-table-column prop="signatureTag" label="서명 태그" min-width="140" show-overflow-tooltip />
    </el-table>
  </el-dialog>

  <el-drawer v-model="cfg.open" :title="`엣지 설정 — ${cfg.edge}`" size="88%" destroy-on-close :before-close="beforeCloseConfig">
    <EdgeConfigEditor v-if="cfg.open" ref="editor" :edge="cfg.edge" @changed="refresh" />
  </el-drawer>
</template>
