<script setup lang="ts">
// D11 팩 카탈로그 (B05, B16-8): 미러의 수집 드라이버(iiot/edge-driver/*)와 명령 링크(iiot/edge-cmdlink/*)를 탭으로 나눠 보여 준다.
// 버전·ring 태그·서명 검증(드라이버 서명 키, D-7)·종류 검사·스키마 표·쓰는 엣지. 조회 전용
import { computed, reactive, ref } from 'vue'
import { api, qs } from '../api'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { CmdLinkList, DriverDetail, DriverList, DriverRow, PackKind } from '../types'
import { act, fmtTime, shortDigest, usePolling } from '../util'

const tab = ref<PackKind>('DRIVER')
const drivers = ref<DriverList | null>(null)
const links = ref<CmdLinkList | null>(null)
let forceRefresh = false
const { error, refresh } = usePolling(async () => {
  const r = forceRefresh || undefined
  // 첫 요청이 미러를 새로 읽으면 두 번째는 캐시를 쓴다
  drivers.value = await api.get<DriverList>('/drivers' + qs({ refresh: r }))
  links.value = await api.get<CmdLinkList>('/cmdlinks')
  forceRefresh = false
}, 30000)
function rescan() {
  forceRefresh = true
  refresh()
}

const head = computed(() => drivers.value ?? links.value)
const rows = computed<DriverRow[]>(() => (tab.value === 'DRIVER' ? drivers.value?.drivers : links.value?.cmdlinks) ?? [])
const label = (k: PackKind) => (k === 'DRIVER' ? '수집 드라이버' : '명령 링크')

const det = reactive({ open: false, kind: 'DRIVER' as PackKind, name: '', detail: null as DriverDetail | null, version: '' })
async function openDetail(row: DriverRow) {
  Object.assign(det, { open: true, kind: tab.value, name: row.name, detail: null, version: '' })
  const path = tab.value === 'DRIVER' ? '/drivers/' : '/cmdlinks/'
  const d = await act(() => api.get<DriverDetail>(path + encodeURIComponent(row.name)))
  if (d) {
    det.detail = d
    det.version = d.versions.find((v) => v.usable)?.version ?? d.versions[0]?.version ?? ''
  }
}
const sel = () => det.detail?.versions.find((v) => v.version === det.version) ?? null
const kindMismatch = (errs: string[]) => errs.some((e) => e.startsWith('종류 불일치'))
</script>

<template>
  <PageHead title="D11 팩 카탈로그" :error="error">
    <el-button @click="rescan">미러 다시 읽기</el-button>
  </PageHead>

  <el-card shadow="never" class="card">
    <div class="toolbar">
      <span>미러 <span class="mono">{{ head?.registry ?? '-' }}</span></span>
      <StatusTag :ok="head?.reachable ?? null" yes="연결" no="불통" />
      <span>드라이버 서명 공개키: <span class="mono">{{ head?.keys?.length ? head.keys.join(', ') : '없음' }}</span></span>
      <span class="muted">조회 {{ fmtTime(head?.scannedAt) }}</span>
    </div>
    <el-alert v-if="head?.message" type="warning" :closable="false" :title="head.message" style="margin-top: 8px" />
    <div class="muted" style="margin-top: 8px">
      팩은 플랫폼 조직의 CI가 드라이버 서명 키(driver-sign)로 서명해 올립니다 (bundlectl push-driver·push-cmdlink). 명령 링크도 같은 키를 쓰고,
      쓰기 코드와 읽기 코드는 저장소·팩 종류(kind)·검수 기록(명령 링크는 리뷰 2인 이상)으로 구분합니다. 번들 키로 서명한 팩은 "서명 없음"입니다.
      저장소와 종류가 어긋난 팩(예: 드라이버 저장소에 명령 링크 layer)은 무효로 표시합니다.
      엣지 설정을 게시할 때 이 카탈로그로 검사합니다: 버전을 고정하면 그 버전, 아니면 엣지 ring 태그가 가리키는 버전의
      <span class="mono">schema/connector.schema.json</span>으로 장치(수집 드라이버)와 명령(명령 링크)을 검사하고, 스키마가 없는 팩을 쓰면 게시하지 않습니다.
    </div>
  </el-card>

  <el-tabs v-model="tab">
    <el-tab-pane :label="`수집 드라이버 (${drivers?.drivers.length ?? 0})`" name="DRIVER" />
    <el-tab-pane :label="`명령 링크 (${links?.cmdlinks.length ?? 0})`" name="CMDLINK" />
  </el-tabs>

  <el-card shadow="never">
    <div class="muted" style="margin-bottom: 6px">저장소 <span class="mono">{{ tab === 'DRIVER' ? 'iiot/edge-driver/*' : 'iiot/edge-cmdlink/*' }}</span></div>
    <el-table :data="rows" size="small" border :empty-text="`미러에 ${label(tab)} 팩이 없습니다`">
      <el-table-column :label="label(tab)" width="130">
        <template #default="{ row }">
          <b class="mono">{{ row.name }}</b>
          <el-tag v-if="!row.valid" size="small" type="danger" style="margin-left: 4px">무효</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="사용 가능 최신" width="120">
        <template #default="{ row }">
          <span v-if="row.latest" class="mono">{{ row.latest }}</span>
          <el-tag v-else size="small" type="danger">없음</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="버전 (서명·검사)" min-width="280">
        <template #default="{ row }">
          <span v-if="!row.inMirror" class="muted">미러에 없음</span>
          <el-tag v-for="v in row.versions" :key="v.version" size="small" :type="v.usable ? (v.hasSchema ? 'success' : 'warning') : 'danger'" style="margin: 0 4px 2px 0"
            :title="[...v.errors, v.schemaError ?? ''].filter(Boolean).join('\n') || ('서명 키 ' + (v.signedBy ?? '없음'))">
            {{ v.version }} {{ v.signed ? '서명' : '무서명' }}{{ kindMismatch(v.errors) ? ' · 종류 불일치' : v.errors.length ? ' · 오류' : '' }}{{ v.hasSchema ? '' : ' · 스키마 없음' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="ring 태그" min-width="170">
        <template #default="{ row }">
          <span v-for="(v, r) in row.rings" :key="r" class="mono" style="margin-right: 8px">{{ r }}→{{ v ?? '?' }}</span>
          <span v-if="!Object.keys(row.rings).length" class="muted">-</span>
        </template>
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

  <el-drawer v-model="det.open" :title="`${label(det.kind)} — ${det.name}`" size="65%">
    <template v-if="det.detail">
      <div class="toolbar">
        <span class="mono">{{ det.detail.repo }}</span>
        <el-select v-if="det.detail.versions.length" v-model="det.version" size="small" style="width: 140px">
          <el-option v-for="v in det.detail.versions" :key="v.version" :label="v.version" :value="v.version" />
        </el-select>
      </div>
      <el-alert v-for="(p, i) in det.detail.problems" :key="'p' + i" type="warning" :closable="false" :title="p" style="margin-bottom: 6px" />
      <template v-if="sel()">
        <el-descriptions :column="2" size="small" border class="card">
          <el-descriptions-item label="다이제스트"><span class="mono" :title="sel()!.digest ?? ''">{{ shortDigest(sel()!.digest) }}</span></el-descriptions-item>
          <el-descriptions-item label="서명 (드라이버 서명 키)">
            <StatusTag :ok="sel()!.signed" :yes="'검증됨 (' + (sel()!.signedBy ?? '') + ')'" no="서명 없음 또는 검증 실패" />
          </el-descriptions-item>
          <el-descriptions-item label="종류·저장소">
            <StatusTag :ok="!kindMismatch(sel()!.errors)" :yes="det.kind === 'DRIVER' ? 'EdgeDriver' : 'EdgeCommandLink'" no="종류 불일치 (무효)" />
          </el-descriptions-item>
          <el-descriptions-item label="제작">{{ sel()!.maker ?? '-' }}</el-descriptions-item>
          <el-descriptions-item label="검수">{{ sel()!.review?.id ?? '-' }} (리뷰 {{ sel()!.review?.reviewers ?? '-' }}인)</el-descriptions-item>
          <el-descriptions-item v-if="det.kind === 'DRIVER'" label="방식">{{ sel()!.mode ?? '-' }}</el-descriptions-item>
          <el-descriptions-item v-if="det.kind === 'DRIVER'" label="SPI·최소 수집 호스트">{{ sel()!.spiVersion ?? '-' }} · {{ sel()!.minHostVer ?? '-' }}</el-descriptions-item>
          <el-descriptions-item v-else label="SPI·최소 cmd">{{ sel()!.spiVersion ?? '-' }} · {{ sel()!.minCmdVer ?? '-' }}</el-descriptions-item>
          <el-descriptions-item v-if="det.kind === 'DRIVER'" label="자원">{{ sel()!.resources?.cpus ?? '0.5' }} CPU · {{ sel()!.resources?.memory ?? '512m' }}</el-descriptions-item>
          <el-descriptions-item label="egress">{{ sel()!.egress?.map((g) => g.proto + '/' + g.port).join(', ') || '-' }}</el-descriptions-item>
          <el-descriptions-item label="ring">{{ sel()!.rings.join(', ') || '-' }}</el-descriptions-item>
        </el-descriptions>
        <el-alert v-if="sel()!.errors.length" type="error" :closable="false" class="card" :title="`검사 오류 ${sel()!.errors.length}건 — 게시 검사에 쓰지 않습니다`">
          <ul style="margin: 4px 0; padding-left: 18px"><li v-for="(e, i) in sel()!.errors" :key="i">{{ e }}</li></ul>
        </el-alert>

        <h4>커넥터 스키마 <span class="muted mono">schema/connector.schema.json</span></h4>
        <el-alert v-if="sel()!.schemaError" type="error" :closable="false" class="card" :title="sel()!.schemaError!"
          description="이 버전을 쓰는 엣지 설정은 게시할 수 없습니다 (D-4)." />
        <div class="muted" style="margin-bottom: 6px">
          {{ det.kind === 'DRIVER' ? '검사 대상: 장치 1대 (endpoint, scanIntervalMs, params, tags[].addr·params)' : '검사 대상: 장치의 command (base, params)와 장치 endpoint' }}
        </div>
        <el-table v-if="sel()!.schemaRows?.length" :data="sel()!.schemaRows" size="small" border>
          <el-table-column label="필드" min-width="170"><template #default="{ row }"><span class="mono">{{ row.path }}</span></template></el-table-column>
          <el-table-column prop="type" label="타입" width="90" />
          <el-table-column label="필수" width="60"><template #default="{ row }">{{ row.required ? '예' : '' }}</template></el-table-column>
          <el-table-column label="허용 값" min-width="140"><template #default="{ row }"><span class="mono">{{ row.allowed ?? '' }}</span></template></el-table-column>
          <el-table-column label="패턴" min-width="140"><template #default="{ row }"><span class="mono">{{ row.pattern ?? '' }}</span></template></el-table-column>
          <el-table-column prop="range" label="범위" min-width="120" />
          <el-table-column label="설명" min-width="180">
            <template #default="{ row }">{{ row.description ?? '' }}<span v-if="row.branch" class="muted"> ({{ row.branch }})</span></template>
          </el-table-column>
        </el-table>
        <details v-if="sel()!.schemaJson" style="margin-top: 6px">
          <summary class="muted">스키마 원문</summary>
          <pre class="mono" style="background: #f9fafb; padding: 8px; font-size: 12px; overflow-x: auto">{{ sel()!.schemaJson }}</pre>
        </details>

        <h4>{{ det.kind === 'DRIVER' ? 'driver.yaml' : 'cmdlink.yaml' }}</h4>
        <pre class="mono" style="background: #f9fafb; padding: 8px; font-size: 12px; overflow-x: auto">{{ sel()!.manifestYaml ?? '(읽지 못함)' }}</pre>
      </template>
      <h4>쓰는 엣지 ({{ det.detail.edgeCount }})</h4>
      <el-table :data="det.detail.edges" size="small" border :empty-text="`이 ${label(det.kind)}를 쓰는 엣지 설정이 없습니다`">
        <el-table-column prop="edgeNodeId" label="엣지" />
        <el-table-column label="버전" width="140"><template #default="{ row }">{{ row.version ?? (row.ring ? row.ring + ' 따름' : 'ring 따름') }}</template></el-table-column>
        <el-table-column label="장치 수" width="80"><template #default="{ row }">{{ row.devices }}</template></el-table-column>
        <el-table-column label="설정" width="110"><template #default="{ row }"><el-tag v-if="row.needsMigration" size="small" type="warning">v1 (변환 필요)</el-tag><span v-else>v2</span></template></el-table-column>
        <el-table-column label="게시" width="80"><template #default="{ row }">{{ row.published ? '게시됨' : '미게시' }}</template></el-table-column>
      </el-table>
    </template>
  </el-drawer>
</template>
