<script setup lang="ts">
// K4 사이트 온보딩: 사이트 목록, 토픽·계정 상태, 마지막 수신 시각 / 사이트 추가, 접속 패키지 내보내기, 사이트 중지
import { onMounted, onUnmounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { api } from '../api'
import { aclResource, askReason, certStateType, confirmed, download, fmtAgo, fmtDays, fmtNum, fmtTime, pretty, showError } from '../util'
import { useAuth } from '../stores/auth'

const sites = ref<any[]>([])
const loading = ref(false)
const add = reactive({ open: false, site: '', busy: false, steps: [] as any[] })
const pkg = reactive({ open: false, site: '', json: '', detail: null as any })
const detail = reactive({ open: false, data: null as any })
// v1.1: 브리지 인증서 만료일, 사이트 폐기(admin), 후속 조치
const auth = useAuth()
const isAdmin = () => auth.can('admin')
const followUps = ref<any[]>([])
const cert = reactive({ open: false, site: '', pem: '', busy: false })

function openCert(site: string) {
  Object.assign(cert, { open: true, site, pem: '' })
}
async function submitCert() {
  cert.busy = true
  try {
    const r = await api.post(`/sites/${cert.site}/bridge-cert`, { pem: cert.pem })
    ElMessage.success(`브리지 인증서를 등록했습니다 (만료 ${fmtTime(r.notAfter)})`)
    cert.open = false
    await load()
  } catch (e) {
    showError(e)
  } finally {
    cert.busy = false
  }
}
async function decommission(row: any) {
  const a = await askReason(`사이트 폐기: ${row.site}`, true)
  if (!a) return
  try {
    const r = await confirmed(`사이트 폐기 ${row.site}`, (confirmToken) => api.del(`/sites/${row.site}`, { ...a, confirmToken }),
      (i) => `${i.warning}\n토픽 ${i.topicsPresent}개(레코드 ${i.recordsTotal}건)와 ACL ${i.acls}건을 지우고 사이트 목록에서 뺍니다.`)
    if (r) {
      ElMessage.success(`${row.site} 를 폐기했습니다. 사내 PKI 에 브리지 인증서 폐기를 요청하세요`)
      await load()
    }
  } catch (e) {
    showError(e)
  }
}
async function followDone(id: number) {
  try {
    await api.post(`/sites/followups/${id}/done`)
    await load()
  } catch (e) {
    showError(e)
  }
}

const FORMAT = /^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$/
let timer: number | undefined

const tag = (s: string) => ({ RECEIVING: 'success', WAITING: 'info', SILENT: 'warning', STOPPED: 'danger' } as Record<string, string>)[s] || 'info'

async function load() {
  loading.value = true
  try {
    sites.value = await api.get('/sites')
    followUps.value = await api.get('/sites/followups')
  } catch (e) {
    showError(e)
  } finally {
    loading.value = false
  }
}

function openAdd() {
  Object.assign(add, { open: true, site: '', steps: [] })
}
async function submitAdd() {
  if (!FORMAT.test(add.site)) {
    ElMessage.warning('사이트 코드 형식은 {법인}-{사업부코드}-{위치코드} 입니다 (예: HHI-D01-P03)')
    return
  }
  add.busy = true
  try {
    const r = await api.post('/sites', { site: add.site })
    add.steps = r.steps
    ElMessage.success(`${add.site} 의 토픽 7개와 bridge-${add.site} 계정·ACL 을 만들었습니다`)
    await load()
  } catch (e) {
    showError(e)
  } finally {
    add.busy = false
  }
}

async function openPackage(site: string) {
  try {
    const [p, d] = await Promise.all([api.get(`/sites/${site}/package`), api.get(`/sites/${site}`)])
    Object.assign(pkg, { open: true, site, json: JSON.stringify(p, null, 2), detail: d })
  } catch (e) {
    showError(e)
  }
}
function savePackage() {
  download(`kafka-connection-${pkg.site}.json`, pkg.json)
}
async function copyPackage() {
  try {
    await navigator.clipboard.writeText(pkg.json)
    ElMessage.success('복사했습니다')
  } catch {
    ElMessage.warning('복사하지 못했습니다. 파일로 저장하세요')
  }
}

async function openDetail(site: string) {
  try {
    detail.data = await api.get(`/sites/${site}`)
    detail.open = true
  } catch (e) {
    showError(e)
  }
}

async function stop(site: string) {
  try {
    await ElMessageBox.confirm(
      `bridge-${site} 계정의 권한을 모두 거둡니다. 브리지는 더 이상 쓰거나 읽을 수 없습니다. 토픽은 보존 기간이 지날 때까지 남습니다.`,
      `사이트 중지: ${site}`,
      { confirmButtonText: '중지', cancelButtonText: '취소', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await api.post(`/sites/${site}/stop`)
    ElMessage.success(`${site} 를 중지했습니다`)
    await load()
  } catch (e) {
    showError(e)
  }
}
async function resume(site: string) {
  try {
    await api.post(`/sites/${site}/resume`)
    ElMessage.success(`${site} 를 재개했습니다 (ACL 다시 부여)`)
    await load()
  } catch (e) {
    showError(e)
  }
}

onMounted(() => {
  load()
  timer = window.setInterval(load, 10000)
})
onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <h2 class="page-title">사이트 온보딩 <span class="code">K4</span></h2>
  <div class="toolbar">
    <span class="hint">사이트를 추가하면 사이트별 토픽 7개와 bridge-{site} 계정·ACL 을 만들고, 접속 패키지를 내보낼 수 있습니다. 첫 레코드가 iiot.raw.{site} 에 오면 "수신 중"이 됩니다.</span>
    <span class="spacer" />
    <el-button :loading="loading" @click="load">새로 고침</el-button>
    <el-button type="primary" @click="openAdd">사이트 추가</el-button>
  </div>

  <div class="section">
    <el-table :data="sites" size="small" empty-text="등록된 사이트가 없습니다. '사이트 추가'로 시작하세요">
      <el-table-column label="사이트" min-width="140"><template #default="{ row }"><el-button link type="primary" @click="openDetail(row.site)">{{ row.site }}</el-button></template></el-table-column>
      <el-table-column label="상태" width="110"><template #default="{ row }"><el-tag :type="tag(row.status)" size="small">{{ row.statusLabel }}</el-tag></template></el-table-column>
      <el-table-column label="토픽" width="110">
        <template #default="{ row }"><el-tag :type="row.topicsOk ? 'success' : 'warning'" size="small">{{ row.topicsPresent ?? '-' }} / {{ row.topicsExpected ?? 7 }}</el-tag></template>
      </el-table-column>
      <el-table-column label="계정 · ACL" min-width="210">
        <template #default="{ row }"><span class="mono">{{ row.principal }}</span> <el-tag :type="row.aclsOk ? 'success' : 'warning'" size="small">{{ row.aclsPresent ?? '-' }} / {{ row.aclsExpected ?? '-' }}</el-tag></template>
      </el-table-column>
      <el-table-column label="마지막 수신" min-width="210"><template #default="{ row }">{{ row.lastReceivedAt ? fmtTime(row.lastReceivedAt) + ' (' + fmtAgo(row.lastReceivedAt) + ')' : '-' }}</template></el-table-column>
      <el-table-column label="raw 레코드" width="120"><template #default="{ row }">{{ fmtNum(row.rawRecords) }}</template></el-table-column>
      <el-table-column label="브리지 인증서 만료" min-width="210">
        <template #default="{ row }">
          <el-tag :type="certStateType[row.bridgeCert?.state ?? 'UNKNOWN']" size="small">{{ row.bridgeCert?.notAfter ? fmtTime(row.bridgeCert.notAfter).slice(0, 10) + ' · ' + fmtDays(row.bridgeCert.daysLeft) : '등록 안 됨' }}</el-tag>
          <el-button size="small" link type="primary" @click="openCert(row.site)">등록</el-button>
        </template>
      </el-table-column>
      <el-table-column label="추가" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column label="" width="300" fixed="right">
        <template #default="{ row }">
          <el-button size="small" :disabled="row.status === 'STOPPED'" @click="openPackage(row.site)">접속 패키지</el-button>
          <el-button v-if="row.status !== 'STOPPED'" size="small" type="danger" plain @click="stop(row.site)">중지</el-button>
          <el-button v-else size="small" type="success" plain @click="resume(row.site)">재개</el-button>
          <el-button v-if="row.status === 'STOPPED' && isAdmin()" size="small" type="danger" @click="decommission(row)">폐기</el-button>
        </template>
      </el-table-column>
    </el-table>
    <div class="hint" style="margin-top: 6px">사이트 폐기(admin): 중지하고 iiot.raw 유입이 0 인 사이트만. 가장 긴 보존 기간(30일)이 지나기 전이면 사유와 승인자가 필요합니다. 토픽 7개와 bridge 계정·ACL 을 지우고 사이트 목록에서 뺍니다.</div>
  </div>

  <div v-if="followUps.length" class="section">
    <h3>후속 조치 (사람이 해야 하는 일)</h3>
    <el-table :data="followUps" size="small" max-height="220">
      <el-table-column label="시각" width="170"><template #default="{ row }">{{ fmtTime(row.created_at) }}</template></el-table-column>
      <el-table-column label="종류" prop="kind" width="120" />
      <el-table-column label="대상" prop="target" width="200" />
      <el-table-column label="내용" prop="note" />
      <el-table-column label="" width="150">
        <template #default="{ row }"><el-tag v-if="row.done_at" type="success" size="small">완료 ({{ row.done_by }})</el-tag><el-button v-else size="small" @click="followDone(row.id)">완료 처리</el-button></template>
      </el-table-column>
    </el-table>
  </div>

  <el-dialog v-model="cert.open" :title="`브리지 인증서 등록: ${cert.site}`" width="640px">
    <div class="hint" style="margin-bottom: 8px">콘솔은 브리지 인증서를 볼 수 없습니다. 인증서(PEM, 공개 부분만 — 개인 키는 넣지 마세요)를 등록하면 만료일을 보여 주고 30일 전부터 경보합니다. CN 은 bridge-{{ cert.site }} 여야 합니다.</div>
    <el-input v-model="cert.pem" type="textarea" :rows="10" placeholder="-----BEGIN CERTIFICATE-----" />
    <template #footer>
      <el-button @click="cert.open = false">취소</el-button>
      <el-button type="primary" :loading="cert.busy" @click="submitCert">등록</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="add.open" title="사이트 추가" width="560px">
    <el-form label-width="100px" @submit.prevent="submitAdd">
      <el-form-item label="사이트 코드">
        <el-input v-model="add.site" placeholder="HHI-D01-P03" @input="(v: string) => (add.site = v.toUpperCase())" />
        <div class="hint">형식: {법인}-{사업부코드}-{위치코드}. 이 Kafka 영역의 사업부 코드와 같아야 합니다.</div>
      </el-form-item>
    </el-form>
    <el-table v-if="add.steps.length" :data="add.steps" size="small">
      <el-table-column label="종류" prop="kind" width="80" />
      <el-table-column label="이름"><template #default="{ row }"><span class="mono">{{ row.name }}</span></template></el-table-column>
      <el-table-column label="결과" prop="status" width="120" />
    </el-table>
    <template #footer>
      <el-button @click="add.open = false">닫기</el-button>
      <el-button v-if="add.steps.length" @click="add.open = false; openPackage(add.site)">접속 패키지 내보내기</el-button>
      <el-button v-else type="primary" :loading="add.busy" @click="submitAdd">추가</el-button>
    </template>
  </el-dialog>

  <el-dialog v-model="pkg.open" :title="`접속 패키지: ${pkg.site}`" width="760px">
    <el-alert type="info" :closable="false" title="브리지 인증서 발급 안내" style="margin-bottom: 10px">
      <div v-if="pkg.detail?.certGuide">
        <div>주체: <span class="mono">CN={{ pkg.detail.certGuide.subjectCn }}, OU={{ pkg.detail.certGuide.subjectOu }}</span> · 키 형식 {{ pkg.detail.certGuide.keyFormat }}</div>
        <div>{{ pkg.detail.certGuide.production }}</div>
        <div>{{ pkg.detail.certGuide.dev }}</div>
        <div>{{ pkg.detail.certGuide.rotation }}</div>
      </div>
    </el-alert>
    <div class="hint" style="margin-bottom: 6px">이 파일을 사이트 콘솔에서 가져오면 브리지가 연결됩니다 (스펙 00 §6.5). 개인키는 들어 있지 않습니다.</div>
    <pre class="json">{{ pkg.json }}</pre>
    <template #footer>
      <el-button @click="copyPackage">복사</el-button>
      <el-button type="primary" @click="savePackage">파일로 저장</el-button>
    </template>
  </el-dialog>

  <el-drawer v-model="detail.open" :title="`사이트 ${detail.data?.site ?? ''}`" size="620px">
    <template v-if="detail.data">
      <el-descriptions :column="2" size="small" border>
        <el-descriptions-item label="상태"><el-tag :type="tag(detail.data.status)" size="small">{{ detail.data.statusLabel }}</el-tag></el-descriptions-item>
        <el-descriptions-item label="계정"><span class="mono">{{ detail.data.principal }}</span></el-descriptions-item>
        <el-descriptions-item label="컨슈머 그룹"><span class="mono">{{ detail.data.consumerGroup }}</span></el-descriptions-item>
        <el-descriptions-item label="raw 레코드">{{ fmtNum(detail.data.rawRecords) }}</el-descriptions-item>
        <el-descriptions-item label="첫 수신">{{ fmtTime(detail.data.firstReceivedAt) }}</el-descriptions-item>
        <el-descriptions-item label="마지막 수신">{{ fmtTime(detail.data.lastReceivedAt) }}</el-descriptions-item>
        <el-descriptions-item label="추가">{{ fmtTime(detail.data.createdAt) }} ({{ detail.data.createdBy }})</el-descriptions-item>
        <el-descriptions-item label="중지">{{ fmtTime(detail.data.stoppedAt) }}</el-descriptions-item>
      </el-descriptions>
      <h4>토픽</h4>
      <el-table :data="detail.data.topics" size="small">
        <el-table-column label="토픽"><template #default="{ row }"><span class="mono">{{ row.name }}</span></template></el-table-column>
        <el-table-column label="파티션" width="110"><template #default="{ row }">{{ row.partitions ?? '-' }} / {{ row.expectedPartitions }}</template></el-table-column>
        <el-table-column label="상태" width="90"><template #default="{ row }"><el-tag :type="row.present && !row.drift.length ? 'success' : 'warning'" size="small">{{ !row.present ? '없음' : row.drift.length ? '차이' : '정상' }}</el-tag></template></el-table-column>
      </el-table>
      <h4>ACL</h4>
      <el-table :data="detail.data.acls" size="small">
        <el-table-column label="대상"><template #default="{ row }"><span class="mono">{{ aclResource(row.rule) }}</span></template></el-table-column>
        <el-table-column label="동작" width="160"><template #default="{ row }">{{ row.rule.operation }}</template></el-table-column>
        <el-table-column label="상태" width="90"><template #default="{ row }"><el-tag :type="row.present ? 'success' : 'info'" size="small">{{ row.present ? '있음' : '없음' }}</el-tag></template></el-table-column>
      </el-table>
      <h4>인증서 안내</h4>
      <pre class="json">{{ pretty(detail.data.certGuide) }}</pre>
    </template>
  </el-drawer>
</template>
