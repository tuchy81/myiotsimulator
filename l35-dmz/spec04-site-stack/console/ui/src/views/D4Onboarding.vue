<script setup lang="ts">
import { reactive, ref } from 'vue'
import { api } from '../api'
import { useAuth } from '../auth'
import EdgeConfigEditor from '../components/EdgeConfigEditor.vue'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { EdgeDetail, EdgeRevokeResult, EdgeRow, EnrollCode, EnrollPack, IssuedToken } from '../types'
import { ElMessage } from 'element-plus'
import { act, askReason, confirm, copyText, downloadText, fmtTime, shortDigest, usePolling } from '../util'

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
  if (!(await confirm(`${row.edgeNodeId} 등록을 삭제할까요? 살아 있는 인증서는 폐기되고(브로커 접속도 끊김) 토큰과 설정도 함께 지워집니다.`))) return
  await act(() => api.del(path(row.edgeNodeId)), '삭제했습니다 (인증서 폐기 포함)')
  refresh()
}

// 등록 코드: 짧은 임시 번호. 엣지에서 iiot-agent enroll 에 사이트 주소와 이 코드만 넣는다. 한 번만 표시
const codeDlg = reactive({ open: false, edge: '', code: '', site: '', command: '', expiresAt: null as number | null })
async function issueCode(row: EdgeRow) {
  if (['PENDING', 'EXPIRING'].includes(row.enrollState ?? '') && !(await confirm(`${row.edgeNodeId}에는 아직 쓰지 않은 등록 코드나 토큰이 있습니다. 새 코드를 발급하면 이전 코드는 무효가 됩니다. 계속할까요?`))) return
  const r = await act(() => api.post<EnrollCode>(path(row.edgeNodeId) + '/code'))
  if (r) {
    Object.assign(codeDlg, { open: true, edge: row.edgeNodeId, code: r.code, site: r.site, command: r.command, expiresAt: r.expiresAt })
    refresh()
  }
}
function closeCode() {
  codeDlg.code = ''
}

// 등록 꾸러미 (B14 (2)): 토큰 + 사이트 주소 + RA CA 지문을 담은 JSON 한 덩어리. 한 번만 표시
const packDlg = reactive({ open: false, edge: '', json: '', expiresAt: null as number | null, revoked: [] as string[], reissue: false })
function showPack(edge: string, p: EnrollPack, revoked: string[] = [], reissue = false) {
  Object.assign(packDlg, { open: true, edge, json: JSON.stringify(p, null, 2), expiresAt: p.expiresAt, revoked, reissue })
}
async function issuePack(row: EdgeRow) {
  if (['PENDING', 'EXPIRING'].includes(row.enrollState ?? '') && !(await confirm(`${row.edgeNodeId}에는 아직 쓰지 않은 토큰이 있습니다. 새 꾸러미를 발급하면 이전 토큰은 무효가 됩니다. 계속할까요?`))) return
  const r = await act(() => api.post<EnrollPack>(path(row.edgeNodeId) + '/pack'))
  if (r) {
    showPack(row.edgeNodeId, r)
    refresh()
  }
}
async function reissue(row: EdgeRow) {
  if (!(await confirm(`${row.edgeNodeId}의 현재 유효 인증서를 모두 폐기하고 새 등록 꾸러미를 발급할까요? 폐기 즉시 브로커 접속이 끊기고, 새 인증서로 등록할 때까지 재접속이 거부됩니다.`, '재발급'))) return
  const r = await act(() => api.post<EnrollPack>(path(row.edgeNodeId) + '/reissue'))
  if (r) {
    showPack(row.edgeNodeId, r, [], true)
    refresh()
  }
}
async function revokeEdge(row: EdgeRow) {
  const reason = await askReason(`${row.edgeNodeId}의 인증서를 모두 폐기합니다. 브로커 세션을 끊고 재접속을 막습니다 (등록은 남습니다).`, '엣지 폐기')
  if (reason === null) return
  const r = await act(() => api.post<EdgeRevokeResult>(path(row.edgeNodeId) + '/revoke', { reason }))
  if (r) {
    ElMessage.success(`폐기 ${r.revoked.length}건, 접속 금지 ${r.banned ? '등록' : '실패'}, 세션 종료 ${r.kicked ? '함' : '접속 없음'}`)
    refresh()
  }
}
function closePack() {
  packDlg.json = ''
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
async function revokeCode(id: number | string) {
  if (!(await confirm('이 등록 코드를 무효화할까요?'))) return
  await act(() => api.del(`${path(hist.edge)}/codes/${encodeURIComponent(String(id))}`), '등록 코드를 무효화했습니다')
  loadHist()
  refresh()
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
      <el-table-column label="등록 대기" width="150">
        <template #default="{ row }">
          <StatusTag :status="row.enrollState ?? row.tokenStatus" />
          <div v-if="['PENDING', 'EXPIRING'].includes(row.enrollState)" class="muted">만료 {{ fmtTime(row.tokenExpiresAt) }}</div>
          <div v-else-if="row.enrollState === 'USED'" class="muted">사용 {{ fmtTime(row.tokenUsedAt) }}</div>
          <el-tag v-if="row.brokerBanned" size="small" type="danger" style="margin-top: 2px">접속 금지</el-tag>
        </template>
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
      <el-table-column label="동작" width="500">
        <template #default="{ row }">
          <div class="actions">
            <el-button size="small" type="primary" :disabled="!auth.can('operator')" @click="issueCode(row)">등록 코드</el-button>
            <el-button size="small" :disabled="!auth.can('operator')" @click="issuePack(row)">등록 꾸러미</el-button>
            <el-button size="small" :disabled="!auth.can('operator')" @click="issueToken(row)">토큰만</el-button>
            <el-button size="small" type="warning" plain :disabled="!auth.can('operator')" @click="reissue(row)">재발급</el-button>
            <el-button size="small" type="danger" plain :disabled="!auth.can('operator')" @click="revokeEdge(row)">폐기</el-button>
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

  <el-dialog v-model="codeDlg.open" :title="`등록 코드 — ${codeDlg.edge}`" width="560px" :close-on-click-modal="false" @closed="closeCode">
    <el-alert type="warning" :closable="false" show-icon title="이 코드는 지금 한 번만 표시됩니다"
      description="엣지 PC에서 아래 명령을 실행하고 코드를 넣으면 등록됩니다. 인증서가 발급되면 코드는 닫히고, 그 전에는 같은 코드로 5번까지 다시 시도할 수 있습니다." style="margin-bottom: 16px" />
    <div style="text-align: center; margin: 8px 0 16px">
      <div class="muted">등록 코드</div>
      <div class="mono" style="font-size: 36px; font-weight: 600; letter-spacing: 4px; line-height: 1.4">{{ codeDlg.code }}</div>
      <div class="muted">만료: {{ fmtTime(codeDlg.expiresAt) }}</div>
    </div>
    <el-descriptions :column="1" border size="small">
      <el-descriptions-item label="1. 엣지에서 실행"><span class="mono">{{ codeDlg.command }}</span></el-descriptions-item>
      <el-descriptions-item label="2. 물으면 입력"><span class="mono">{{ codeDlg.code }}</span></el-descriptions-item>
      <el-descriptions-item label="사이트 주소"><span class="mono">{{ codeDlg.site }}</span> <span class="muted">(엣지에 /etc/iiot/site 가 있으면 생략)</span></el-descriptions-item>
    </el-descriptions>
    <template #footer>
      <el-button @click="copyText(codeDlg.command)">명령 복사</el-button>
      <el-button @click="copyText(codeDlg.code)">코드 복사</el-button>
      <el-button type="primary" @click="codeDlg.open = false">확인하고 닫기</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="packDlg.open" :title="`${packDlg.reissue ? '재발급 — ' : ''}등록 꾸러미 — ${packDlg.edge}`" width="640px" :close-on-click-modal="false" @closed="closePack">
    <el-alert type="warning" :closable="false" show-icon title="이 꾸러미(토큰 포함)는 지금 한 번만 표시됩니다"
      description="엣지에서 sudo iiot-agent enroll --pack - 에 표준 입력으로 넣거나 파일로 옮긴 뒤 등록이 끝나면 지우세요. 명령 인자·환경변수로 넘기지 마세요. 1회용이며 토큰과 같은 시각에 만료됩니다." style="margin-bottom: 12px" />
    <el-alert v-if="packDlg.reissue" type="info" :closable="false" show-icon title="이전 인증서를 폐기했습니다" description="브로커 세션을 끊고 재접속을 막았습니다. 이 꾸러미로 새 인증서가 발급되면 접속 금지가 자동으로 풀립니다." style="margin-bottom: 12px" />
    <el-input :model-value="packDlg.json" type="textarea" :rows="12" readonly class="mono" input-style="font-family: ui-monospace, Consolas, monospace; font-size: 12px" />
    <div class="muted" style="margin-top: 8px">만료: {{ fmtTime(packDlg.expiresAt) }}</div>
    <template #footer>
      <el-button @click="copyText(packDlg.json)">복사</el-button>
      <el-button @click="downloadText(`enroll-pack-${packDlg.edge}.json`, packDlg.json)">파일로 받기</el-button>
      <el-button type="primary" @click="packDlg.open = false">확인하고 닫기</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="hist.open" :title="`등록 코드·토큰·설정 번들 이력 — ${hist.edge}`" width="860px">
    <h4 style="margin-top: 0">등록 코드</h4>
    <el-table :data="hist.detail?.codes ?? []" size="small" border empty-text="등록 코드 없음" style="margin-bottom: 16px">
      <el-table-column prop="id" label="ID" width="80" show-overflow-tooltip />
      <el-table-column label="상태" width="90"><template #default="{ row }"><StatusTag :status="row.status" /></template></el-table-column>
      <el-table-column label="발급" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column prop="createdBy" label="발급자" width="90" />
      <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.expiresAt) }}</template></el-table-column>
      <el-table-column label="엣지가 낸 횟수" width="170">
        <template #default="{ row }">{{ row.redeemCount }}<span v-if="row.lastRedeemAddr" class="muted"> · {{ row.lastRedeemAddr }}</span></template>
      </el-table-column>
      <el-table-column label="" width="90">
        <template #default="{ row }">
          <el-button v-if="row.status === 'ACTIVE'" size="small" type="danger" link :disabled="!auth.can('operator')" @click="revokeCode(row.id)">무효화</el-button>
        </template>
      </el-table-column>
    </el-table>
    <h4>토큰</h4>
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
