<script setup lang="ts">
import { ref } from 'vue'
import { ElMessageBox } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { Cert, CertsView, Token } from '../types'
import { act, confirm, fmtTime, usePolling } from '../util'

const auth = useAuth()
const view = ref<CertsView>({ events: [], certs: [], expiring: [] })
const tokens = ref<Token[]>([])
const tab = ref('certs')
const ACTION: Record<string, string> = { enroll: '발급', reenroll: '갱신', revoke: '폐기' }

const { error, refresh } = usePolling(async () => {
  const [v, t] = await Promise.all([api.get<CertsView>('/certs'), api.get<Token[]>('/tokens')])
  view.value = v
  tokens.value = t
})

async function revokeCert(c: Cert) {
  let reason = ''
  try {
    const r = await ElMessageBox.prompt(`${c.edgeNodeId} 인증서(${c.serial})를 폐기 요청합니다. 폐기하면 이 엣지의 브로커 접속이 금지되고, 금지 중에는 다른 인증서로 갱신할 수 없습니다. 다시 붙이려면 D4에서 재발급하세요. 사유를 입력하세요.`, '인증서 폐기', {
      confirmButtonText: '폐기 요청', cancelButtonText: '취소', inputPattern: /\S+/, inputErrorMessage: '사유를 입력하세요', type: 'warning',
    })
    reason = r.value
  } catch {
    return
  }
  await act(() => api.post<Cert>(`/certs/${encodeURIComponent(c.serial)}/revoke`, { reason }), '폐기를 요청했습니다')
  refresh()
}
async function revokeToken(t: Token) {
  if (!(await confirm(`${t.edgeNodeId}의 토큰을 무효화할까요?`))) return
  await act(() => api.del(`/tokens/${encodeURIComponent(String(t.id))}`), '토큰을 무효화했습니다')
  refresh()
}
const certRowClass = ({ row }: { row: Cert }) => (!row.revokedAt && row.daysLeft < 30 ? 'warn-row' : '')
</script>

<template>
  <PageHead title="D7 인증서" :error="error" />
  <el-card shadow="never">
    <el-tabs v-model="tab">
      <el-tab-pane :label="`유효 인증서 (${view.certs.length})`" name="certs" />
      <el-tab-pane :label="`만료 임박 (${view.expiring.length})`" name="expiring" />
      <el-tab-pane label="발급·갱신 이력" name="events" />
      <el-tab-pane :label="`토큰 (${tokens.length})`" name="tokens" />
    </el-tabs>

    <el-table v-if="tab === 'certs' || tab === 'expiring'" :data="tab === 'certs' ? view.certs : view.expiring" size="small" border :row-class-name="certRowClass" empty-text="인증서 없음">
      <el-table-column prop="edgeNodeId" label="엣지" min-width="150" />
      <el-table-column prop="serial" label="일련번호" min-width="180" show-overflow-tooltip />
      <el-table-column prop="subject" label="주체" min-width="200" show-overflow-tooltip />
      <el-table-column label="발급 경로" width="90"><template #default="{ row }">{{ ACTION[row.issuedVia] ?? row.issuedVia }}</template></el-table-column>
      <el-table-column label="시작" width="170"><template #default="{ row }">{{ fmtTime(row.notBefore) }}</template></el-table-column>
      <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.notAfter) }}</template></el-table-column>
      <el-table-column label="잔여" width="90">
        <template #default="{ row }"><el-tag size="small" :type="row.daysLeft < 30 ? 'danger' : 'success'">{{ row.daysLeft }}일</el-tag></template>
      </el-table-column>
      <el-table-column label="상태" min-width="120">
        <template #default="{ row }">
          <template v-if="row.revokedAt"><StatusTag status="REVOKED" /> <span class="muted">{{ row.revokeReason }}</span></template>
          <StatusTag v-else status="ACTIVE" />
        </template>
      </el-table-column>
      <el-table-column label="" width="100">
        <template #default="{ row }">
          <el-button v-if="!row.revokedAt" size="small" type="danger" plain :disabled="!auth.can('operator')" @click="revokeCert(row)">폐기</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-table v-else-if="tab === 'events'" :data="view.events" size="small" border empty-text="이력 없음">
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.ts) }}</template></el-table-column>
      <el-table-column prop="edgeNodeId" label="엣지" min-width="150" />
      <el-table-column label="동작" width="80"><template #default="{ row }">{{ ACTION[row.action] ?? row.action }}</template></el-table-column>
      <el-table-column label="결과" width="90"><template #default="{ row }"><StatusTag :status="row.result" /></template></el-table-column>
      <el-table-column prop="httpStatus" label="HTTP" width="70" />
      <el-table-column prop="reason" label="실패 사유" min-width="200" show-overflow-tooltip />
      <el-table-column prop="serial" label="일련번호" min-width="160" show-overflow-tooltip />
      <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.notAfter) }}</template></el-table-column>
      <el-table-column prop="remoteAddr" label="원격 주소" width="130" />
    </el-table>

    <el-table v-else :data="tokens" size="small" border empty-text="토큰 없음">
      <el-table-column prop="id" label="ID" width="90" show-overflow-tooltip />
      <el-table-column prop="edgeNodeId" label="엣지" min-width="150" />
      <el-table-column label="상태" width="90"><template #default="{ row }"><StatusTag :status="row.status" /></template></el-table-column>
      <el-table-column label="발급" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column prop="createdBy" label="발급자" width="100" />
      <el-table-column label="만료" width="170"><template #default="{ row }">{{ fmtTime(row.expiresAt) }}</template></el-table-column>
      <el-table-column label="사용" width="170"><template #default="{ row }">{{ fmtTime(row.usedAt) }}</template></el-table-column>
      <el-table-column label="무효화" width="170"><template #default="{ row }">{{ fmtTime(row.revokedAt) }}</template></el-table-column>
      <el-table-column label="" width="100">
        <template #default="{ row }">
          <el-button v-if="row.status === 'ACTIVE'" size="small" type="danger" plain :disabled="!auth.can('operator')" @click="revokeToken(row)">무효화</el-button>
        </template>
      </el-table-column>
    </el-table>
  </el-card>
</template>
