<script setup lang="ts">
// D11 드라이버 카탈로그 (B05): 미러의 iiot/edge-driver/* — 버전·ring 태그·서명 검증·driver.yaml·쓰는 엣지 수. 조회 전용
import { reactive, ref } from 'vue'
import { api, qs } from '../api'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { DriverDetail, DriverList, DriverRow } from '../types'
import { act, fmtTime, shortDigest, usePolling } from '../util'

const data = ref<DriverList | null>(null)
let forceRefresh = false
const { error, refresh } = usePolling(async () => {
  data.value = await api.get<DriverList>('/drivers' + qs({ refresh: forceRefresh || undefined }))
  forceRefresh = false
}, 30000)
function rescan() {
  forceRefresh = true
  refresh()
}

const det = reactive({ open: false, name: '', detail: null as DriverDetail | null, version: '' })
async function openDetail(row: DriverRow) {
  Object.assign(det, { open: true, name: row.name, detail: null, version: '' })
  const d = await act(() => api.get<DriverDetail>(`/drivers/${encodeURIComponent(row.name)}`))
  if (d) {
    det.detail = d
    det.version = d.versions[0]?.version ?? ''
  }
}
const sel = () => det.detail?.versions.find((v) => v.version === det.version) ?? null
</script>

<template>
  <PageHead title="D11 드라이버 카탈로그" :error="error">
    <el-button @click="rescan">미러 다시 읽기</el-button>
  </PageHead>

  <el-card shadow="never" class="card">
    <div class="toolbar">
      <span>미러 <span class="mono">{{ data?.registry ?? '-' }}</span></span>
      <StatusTag :ok="data?.reachable ?? null" yes="연결" no="불통" />
      <span>서명 공개키: <span class="mono">{{ data?.keys?.length ? data.keys.join(', ') : '없음' }}</span></span>
      <span class="muted">조회 {{ fmtTime(data?.scannedAt) }}</span>
    </div>
    <el-alert v-if="data?.message" type="warning" :closable="false" :title="data.message" style="margin-top: 8px" />
    <div class="muted" style="margin-top: 8px">
      팩은 플랫폼 조직의 CI가 드라이버 서명 키(driver-sign)로 서명해 올립니다 (bundlectl push-driver). 번들 키로 서명한 팩은 "서명 없음"입니다.
      엣지 설정 게시 때 이 카탈로그로 검사합니다: 서명·검사를 통과한 버전이 없는 드라이버(내장 opcua·modbus·lora 제외)를 쓰면 게시가 거부됩니다.
    </div>
  </el-card>

  <el-card shadow="never">
    <el-table :data="data?.drivers ?? []" size="small" border empty-text="미러에 드라이버 팩이 없습니다">
      <el-table-column label="드라이버" width="130">
        <template #default="{ row }">
          <b class="mono">{{ row.name }}</b>
          <el-tag v-if="row.builtin" size="small" type="info" style="margin-left: 4px">내장</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="사용 가능 최신" width="120">
        <template #default="{ row }">
          <span v-if="row.latest" class="mono">{{ row.latest }}</span>
          <el-tag v-else size="small" type="danger">없음</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="버전 (서명)" min-width="260">
        <template #default="{ row }">
          <span v-if="!row.inMirror" class="muted">미러에 없음</span>
          <el-tag v-for="v in row.versions" :key="v.version" size="small" :type="v.usable ? 'success' : v.signed ? 'warning' : 'danger'" style="margin: 0 4px 2px 0"
            :title="v.errors.length ? v.errors.join('\n') : v.signedBy ? '서명 키 ' + v.signedBy : '서명 없음'">
            {{ v.version }} {{ v.signed ? '서명' : '무서명' }}{{ v.errors.length ? ' · 오류' : '' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="ring 태그" min-width="170">
        <template #default="{ row }">
          <span v-for="(v, r) in row.rings" :key="r" class="mono" style="margin-right: 8px">{{ r }}→{{ v ?? '?' }}</span>
          <span v-if="!Object.keys(row.rings).length" class="muted">-</span>
        </template>
      </el-table-column>
      <el-table-column label="권한" width="110">
        <template #default="{ row }">{{ row.versions[0]?.capabilities?.join(', ') ?? '-' }}</template>
      </el-table-column>
      <el-table-column label="쓰는 엣지" width="90">
        <template #default="{ row }">{{ row.edgeCount }}</template>
      </el-table-column>
      <el-table-column label="문제" min-width="200">
        <template #default="{ row }"><div v-for="(p, i) in row.problems" :key="i" class="muted">{{ p }}</div></template>
      </el-table-column>
      <el-table-column label="" width="80">
        <template #default="{ row }"><el-button size="small" @click="openDetail(row)">상세</el-button></template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-drawer v-model="det.open" :title="`드라이버 — ${det.name}`" size="60%">
    <template v-if="det.detail">
      <div class="toolbar">
        <span class="mono">{{ det.detail.repo }}</span>
        <el-select v-if="det.detail.versions.length" v-model="det.version" size="small" style="width: 140px">
          <el-option v-for="v in det.detail.versions" :key="v.version" :label="v.version" :value="v.version" />
        </el-select>
      </div>
      <template v-if="sel()">
        <el-descriptions :column="2" size="small" border class="card">
          <el-descriptions-item label="다이제스트"><span class="mono" :title="sel()!.digest ?? ''">{{ shortDigest(sel()!.digest) }}</span></el-descriptions-item>
          <el-descriptions-item label="서명">
            <StatusTag :ok="sel()!.signed" :yes="'검증됨 (' + (sel()!.signedBy ?? '') + ')'" no="서명 없음 또는 검증 실패" />
          </el-descriptions-item>
          <el-descriptions-item label="제작">{{ sel()!.maker ?? '-' }}</el-descriptions-item>
          <el-descriptions-item label="검수">{{ sel()!.review?.id ?? '-' }} ({{ sel()!.review?.level ?? '-' }})</el-descriptions-item>
          <el-descriptions-item label="방식·권한">{{ sel()!.mode ?? '-' }} · {{ sel()!.capabilities?.join(', ') ?? '-' }}</el-descriptions-item>
          <el-descriptions-item label="SPI·최소 호스트">{{ sel()!.spiVersion ?? '-' }} · {{ sel()!.minHostVer ?? '-' }}</el-descriptions-item>
          <el-descriptions-item label="자원">{{ sel()!.resources?.cpus ?? '0.5' }} CPU · {{ sel()!.resources?.memory ?? '512m' }}</el-descriptions-item>
          <el-descriptions-item label="ring">{{ sel()!.rings.join(', ') || '-' }}</el-descriptions-item>
        </el-descriptions>
        <el-alert v-if="sel()!.errors.length" type="error" :closable="false" class="card" :title="`검사 오류 ${sel()!.errors.length}건 — 게시 검사에 쓰지 않습니다`">
          <ul style="margin: 4px 0; padding-left: 18px"><li v-for="(e, i) in sel()!.errors" :key="i">{{ e }}</li></ul>
        </el-alert>
        <h4>driver.yaml</h4>
        <pre class="mono" style="background: #f9fafb; padding: 8px; font-size: 12px; overflow-x: auto">{{ sel()!.driverYaml ?? '(읽지 못함)' }}</pre>
      </template>
      <h4>쓰는 엣지 ({{ det.detail.edgeCount }})</h4>
      <el-table :data="det.detail.edges" size="small" border empty-text="이 드라이버를 쓰는 엣지 설정이 없습니다">
        <el-table-column prop="edgeNodeId" label="엣지" />
        <el-table-column label="버전 고정" width="110"><template #default="{ row }">{{ row.version ?? 'ring 따름' }}</template></el-table-column>
        <el-table-column label="쓰기 허용" width="90"><template #default="{ row }">{{ row.allowWrite ? '예' : '-' }}</template></el-table-column>
        <el-table-column label="게시" width="80"><template #default="{ row }">{{ row.published ? '게시됨' : '미게시' }}</template></el-table-column>
      </el-table>
    </template>
  </el-drawer>
</template>
