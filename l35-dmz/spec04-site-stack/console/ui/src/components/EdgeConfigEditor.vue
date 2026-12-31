<script setup lang="ts">
// 엣지 설정(계약 2.0 edge-config.yaml, B16-1) 편집기: YAML 직접 편집 + 장치·태그 표 편집 + CSV 올리기 + 검증·저장·게시
// 수집 드라이버(drivers)·명령 링크(commandLinks) 선택, 장치별 command.link 선택, iiot/v1 설정의 "2.0으로 변환" (B16-8, S4-27)
import { computed, nextTick, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { isMap, parseDocument } from 'yaml'
import { api } from '../api'
import { useAuth } from '../auth'
import type { CmdLinkList, ConfigIssue, DriverList, DriverRow, EdgeConfig, EdgeDetail, MigrateResult, Publish, PublishResult, Validation } from '../types'
import { VALUE_TYPES } from '../types'
import { act, confirm, errMsg, fmtTime, readFileText, shortDigest } from '../util'

type Params = Record<string, unknown>
interface TagCfg { tag?: string; type?: string; engUnit?: string; addr?: string; params?: Params; [k: string]: unknown }
interface CommandCfg { link?: string; base?: string; params?: Params; whitelist?: unknown[]; [k: string]: unknown }
interface DeviceCfg { deviceId?: string; connector?: string; endpoint?: string; scanIntervalMs?: number; params?: Params; tags: TagCfg[]; command?: CommandCfg; [k: string]: unknown }

const props = defineProps<{ edge: string }>()
const emit = defineEmits<{ changed: [] }>()
const auth = useAuth()
const base = computed(() => `/edges/${encodeURIComponent(props.edge)}`)

const yaml = ref('')
const savedYaml = ref('')
const meta = ref<EdgeConfig | null>(null)
const valid = ref<boolean | null>(null)
const errors = ref<string[]>([])
const issues = ref<ConfigIssue[]>([])
const publishes = ref<Publish[]>([])
const tab = ref<'yaml' | 'table'>('yaml')
const devices = ref<DeviceCfg[]>([])
const parseError = ref('')
const busy = ref('')
const loading = ref(false)
let suppress = false

const dirty = computed(() => yaml.value !== savedYaml.value)
const canEdit = computed(() => auth.can('operator'))
// iiot/v1 설정 (계약 1.x 때 저장한 것): 게시할 수 없고 변환이 필요하다
const isV1 = computed(() => /^apiVersion:\s*["']?iiot\/v1["']?\s*$/m.test(yaml.value))

function setResult(r: Validation) {
  valid.value = r.valid
  errors.value = r.errors ?? []
  issues.value = r.issues ?? errors.value.map((e) => ({ scope: 'config', path: '-', message: e }))
}
const scopeLabel = (s: string) => (s === 'config' ? '설정' : s)

async function loadPublishes() {
  try {
    publishes.value = (await api.get<EdgeDetail>(base.value)).publishes ?? []
  } catch {
    publishes.value = []
  }
}

async function load() {
  loading.value = true
  try {
    const c = await api.get<EdgeConfig>(base.value + '/config')
    meta.value = c
    yaml.value = c.yaml ?? ''
    savedYaml.value = c.updatedAt ? yaml.value : '' // 저장된 적이 없으면(시작 템플릿) 저장 필요 상태로 둔다
    setResult(c)
    tab.value = 'yaml'
    await loadPublishes()
  } catch (e) {
    ElMessage.error(errMsg(e))
  } finally {
    loading.value = false
  }
}
watch(() => props.edge, load, { immediate: true })

// ── 팩 선택 (B16-8, D11 카탈로그): yaml의 drivers[]·commandLinks[]를 직접 고친다 ──
type PackKey = 'drivers' | 'commandLinks'
interface PackCfg { name: string; version?: string }
const driverCat = ref<DriverList | null>(null)
const linkCat = ref<CmdLinkList | null>(null)
const newPack = ref<Record<PackKey, string>>({ drivers: '', commandLinks: '' })
async function loadCatalog() {
  try {
    driverCat.value = await api.get<DriverList>('/drivers')
    linkCat.value = await api.get<CmdLinkList>('/cmdlinks')
  } catch {
    // 미러 불통: 선택 목록 없이 이름을 직접 적는다 (게시 때 다시 검사)
  }
}
loadCatalog()
function catRow(key: PackKey, name: string): DriverRow | undefined {
  return (key === 'drivers' ? driverCat.value?.drivers : linkCat.value?.cmdlinks)?.find((d) => d.name === name)
}
const reachable = computed(() => driverCat.value?.reachable ?? null)
function readJs(): Record<string, unknown> | null {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length) return null
  const js = doc.toJS()
  return js && typeof js === 'object' ? (js as Record<string, unknown>) : {}
}
function packsOf(key: PackKey): PackCfg[] {
  const js = readJs()
  const v = js?.[key]
  return Array.isArray(v) ? (v as PackCfg[]).filter((d) => d && typeof d.name === 'string') : []
}
const cfgDrivers = computed(() => packsOf('drivers'))
const cfgLinks = computed(() => packsOf('commandLinks'))
const cfgRing = computed(() => (readJs()?.ring as string | undefined) ?? '')
const connectorOptions = computed(() => Array.from(new Set([...cfgDrivers.value.map((d) => d.name), 'vendor'])))
const linkOptions = computed(() => cfgLinks.value.map((d) => d.name))
function pickable(key: PackKey): string[] {
  const used = new Set(packsOf(key).map((d) => d.name))
  const all = (key === 'drivers' ? driverCat.value?.drivers : linkCat.value?.cmdlinks) ?? []
  return all.filter((d) => d.latest && d.inMirror && !used.has(d.name)).map((d) => d.name).sort()
}
/** 고정 버전 또는 ring 태그가 가리키는 버전 (게시 검사가 쓸 버전). */
function resolvedVersion(key: PackKey, p: PackCfg): string | null {
  if (p.version) return p.version
  const r = catRow(key, p.name)
  return r?.rings?.[cfgRing.value] ?? null
}
function writePacks(key: PackKey, list: PackCfg[]) {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length) {
    ElMessage.error('YAML 문법 오류를 먼저 고치세요: ' + doc.errors[0].message)
    return
  }
  if (!isMap(doc.contents)) doc.contents = doc.createNode({}) as unknown as typeof doc.contents
  const cleanList = list.map((d) => (d.version ? { name: d.name, version: d.version } : { name: d.name }))
  if (cleanList.length) doc.set(key, doc.createNode(cleanList))
  else doc.delete(key)
  // 명령 링크를 쓰면 profiles에 cmd가 있어야 한다 (계약 공통 검사)
  if (key === 'commandLinks' && cleanList.length) {
    const prof = (doc.toJS() as { profiles?: unknown }).profiles
    const list2 = Array.isArray(prof) ? (prof as string[]) : ['core']
    if (!list2.includes('cmd')) doc.set('profiles', doc.createNode([...list2, 'cmd'], { flow: true }))
  }
  yaml.value = doc.toString()
  if (tab.value === 'table') yamlToDevices()
}
function addPack(key: PackKey) {
  const n = newPack.value[key].trim()
  if (!n) return
  writePacks(key, [...packsOf(key), { name: n }])
  newPack.value[key] = ''
}
function setPack(key: PackKey, i: number, patch: Partial<PackCfg>) {
  const list = packsOf(key).map((d) => ({ ...d }))
  Object.assign(list[i], patch)
  writePacks(key, list)
}
function removePack(key: PackKey, i: number) {
  const list = packsOf(key).map((d) => ({ ...d }))
  list.splice(i, 1)
  writePacks(key, list)
}
const packSections: { key: PackKey; title: string; hint: string }[] = [
  { key: 'drivers', title: '수집 드라이버 (drivers)', hint: '장치의 connector는 이 목록(또는 vendor) 중 하나여야 합니다. 장치 설정은 팩의 스키마로 검사합니다 (S4-25·S4-26).' },
  { key: 'commandLinks', title: '명령 링크 (commandLinks)', hint: '명령(command)이 있는 장치의 command.link는 이 목록 중 하나여야 합니다. command.base·params는 링크의 스키마로 검사합니다. profiles에 cmd가 필요합니다.' },
]

// ── 표 편집: yaml → devices (탭 전환 시), devices → yaml (표를 고칠 때마다) ──
function yamlToDevices(): boolean {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length > 0) {
    parseError.value = 'YAML 문법 오류라 표로 열 수 없습니다: ' + doc.errors[0].message
    return false
  }
  const js = (doc.toJS() ?? {}) as { devices?: unknown }
  const list = Array.isArray(js.devices) ? (js.devices as Record<string, unknown>[]) : []
  suppress = true
  devices.value = list
    .filter((d) => d && typeof d === 'object')
    .map((d) => ({ ...d, tags: Array.isArray(d.tags) ? (d.tags as TagCfg[]).map((t) => ({ ...t })) : [] }) as DeviceCfg)
  parseError.value = ''
  nextTick(() => (suppress = false))
  return true
}

function clean<T extends Record<string, unknown>>(o: T): T {
  const out: Record<string, unknown> = {}
  for (const [k, v] of Object.entries(o)) {
    if (v === '' || v === null || v === undefined) continue
    if (typeof v === 'object' && !Array.isArray(v) && Object.keys(v as object).length === 0) continue
    out[k] = v
  }
  return out as T
}

function devicesToYaml() {
  const doc = parseDocument(yaml.value)
  if (!isMap(doc.contents)) doc.contents = doc.createNode({}) as unknown as typeof doc.contents
  const list = devices.value.map((d) => {
    const o: Record<string, unknown> = { ...clean(d), tags: d.tags.map((t) => clean(t)) }
    if (d.command) {
      const c = clean(d.command)
      if (Object.keys(c).length) o.command = c
      else delete o.command
    }
    return o
  })
  doc.set('devices', doc.createNode(list))
  yaml.value = doc.toString()
}
watch(devices, () => {
  if (!suppress && tab.value === 'table') devicesToYaml()
}, { deep: true })

function onTab(name: string | number) {
  if (name === 'table' && !yamlToDevices()) {
    ElMessage.error(parseError.value)
    nextTick(() => (tab.value = 'yaml'))
  }
}

function addDevice() {
  devices.value.push({ deviceId: '', connector: cfgDrivers.value[0]?.name ?? '', endpoint: '', scanIntervalMs: 1000, tags: [] })
}
async function removeDevice(i: number) {
  if (await confirm(`장치 ${devices.value[i].deviceId || i + 1}와 태그를 모두 지울까요?`)) devices.value.splice(i, 1)
}
// params는 팩마다 키가 달라 JSON 한 줄로 편집한다 (키·값 검사는 팩 스키마가 한다)
function paramsText(p?: Params): string {
  return p && Object.keys(p).length ? JSON.stringify(p) : ''
}
function setParams(target: { params?: Params }, text: string) {
  const t = text.trim()
  if (!t) {
    delete target.params
    return
  }
  try {
    const v = JSON.parse(t)
    if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error('객체가 아닙니다')
    target.params = v as Params
  } catch (e) {
    ElMessage.error('params는 JSON 객체로 적습니다 (예: {"unitId": 1}): ' + errMsg(e))
  }
}
function toggleCommand(d: DeviceCfg, on: boolean) {
  if (on) d.command = { link: linkOptions.value[0] ?? '', base: '', whitelist: [] }
  else delete d.command
}

// ── 동작 ──
async function importCsv(file: File) {
  try {
    const csv = await readFileText(file)
    busy.value = 'csv'
    const r = await act(() => api.post<EdgeConfig>(base.value + '/config/import-csv', { yaml: yaml.value, csv }), 'CSV를 반영했습니다 (아직 저장 전)')
    if (r) {
      yaml.value = r.yaml
      setResult(r)
      if (tab.value === 'table' && !yamlToDevices()) tab.value = 'yaml'
    }
  } catch (e) {
    ElMessage.error(errMsg(e))
  } finally {
    busy.value = ''
  }
  return false
}

async function validate() {
  busy.value = 'validate'
  const r = await act(() => api.post<Validation>(base.value + '/config/validate', { yaml: yaml.value }))
  busy.value = ''
  if (r) {
    setResult(r)
    if (r.valid) ElMessage.success('검증 통과')
    else ElMessage.warning(`검증 오류 ${r.errors?.length ?? 0}건`)
  }
}

async function save(): Promise<boolean> {
  busy.value = 'save'
  const r = await act(() => api.put<EdgeConfig>(base.value + '/config', { yaml: yaml.value }))
  busy.value = ''
  if (!r) return false
  meta.value = r
  savedYaml.value = yaml.value
  setResult(r)
  if (r.valid) ElMessage.success('저장했습니다')
  else ElMessage.warning('저장했지만 검증 오류가 있어 게시할 수 없습니다')
  emit('changed')
  return r.valid
}

async function publish() {
  if (isV1.value) {
    ElMessage.warning('iiot/v1 설정은 게시할 수 없습니다. 먼저 "2.0으로 변환"하세요')
    return
  }
  if (dirty.value) {
    if (!(await confirm('저장하지 않은 변경이 있습니다. 저장한 뒤 게시할까요?'))) return
    if (!(await save())) return
  } else if (!(await confirm(`${props.edge} 설정을 서명해 미러에 게시할까요?`))) return
  busy.value = 'publish'
  const r = await act(() => api.post<PublishResult>(base.value + '/config/publish'))
  busy.value = ''
  if (r) {
    ElMessage.success('게시했습니다: ' + shortDigest(r.digest))
    if (meta.value) meta.value = { ...meta.value, publishedDigest: r.digest, publishedAt: r.publishedAt }
    await loadPublishes()
    emit('changed')
  } else {
    await validate() // 거부 사유를 장치·경로별로 보여 준다 (S4-26)
  }
}

// ── 2.0으로 변환 (B16-8, S4-27): 미리보기 → 저장 (게시는 따로) ──
const mig = ref<{ open: boolean; result: MigrateResult | null }>({ open: false, result: null })
async function migratePreview() {
  busy.value = 'migrate'
  const r = await act(() => api.post<MigrateResult>(base.value + '/config/migrate', { yaml: yaml.value }))
  busy.value = ''
  if (r) mig.value = { open: true, result: r }
}
async function migrateApply() {
  if (!(await confirm('변환 결과를 저장할까요? 게시는 따로 합니다.'))) return
  busy.value = 'migrate-apply'
  const r = await act(() => api.post<MigrateResult>(base.value + '/config/migrate?apply=true', { yaml: yaml.value }), '2.0 설정으로 저장했습니다')
  busy.value = ''
  if (r) {
    mig.value.open = false
    await load()
    emit('changed')
  }
}
function migrateToEditor() {
  if (!mig.value.result) return
  yaml.value = mig.value.result.yaml
  if (mig.value.result.validation) setResult(mig.value.result.validation)
  mig.value.open = false
  tab.value = 'yaml'
  ElMessage.info('변환 결과를 편집기에 넣었습니다. 변환 실패 항목을 고친 뒤 저장하세요')
}

defineExpose({ dirty })
</script>

<template>
  <div v-loading="loading">
    <el-alert v-if="isV1" type="warning" :closable="false" class="card" show-icon
      title="계약 1.x 설정(iiot/v1)입니다 — 계약 2.0 스택에서는 게시할 수 없습니다">
      <div>옛 필드(nodeId·address·host·conn-* 프로파일·allowWrite 등)를 2.0 형식(addr·params·drivers·commandLinks)으로 바꿉니다. 변환 결과를 먼저 보여 주고, 확인하면 저장합니다.</div>
      <el-button size="small" type="warning" style="margin-top: 6px" :disabled="!canEdit" :loading="busy === 'migrate'" @click="migratePreview">2.0으로 변환</el-button>
    </el-alert>
    <div class="toolbar">
      <el-upload :show-file-list="false" accept=".csv,text/csv" :before-upload="importCsv" :disabled="!canEdit || isV1">
        <el-button :disabled="!canEdit || isV1" :loading="busy === 'csv'">CSV 업로드</el-button>
      </el-upload>
      <el-button :disabled="!canEdit" :loading="busy === 'validate'" @click="validate">검증</el-button>
      <el-button type="primary" :disabled="!canEdit" :loading="busy === 'save'" @click="save">저장</el-button>
      <el-button type="success" :disabled="!canEdit || isV1" :loading="busy === 'publish'" @click="publish">게시</el-button>
      <el-tag v-if="dirty" type="warning" size="small">저장 안 됨</el-tag>
      <el-tag v-if="valid !== null" :type="valid ? 'success' : 'danger'" size="small">{{ valid ? '검증 통과' : '검증 오류' }}</el-tag>
      <span class="muted">
        저장 {{ fmtTime(meta?.updatedAt) }} {{ meta?.updatedBy ?? '' }} · 게시 {{ fmtTime(meta?.publishedAt) }}
        <span class="mono" :title="meta?.publishedDigest ?? ''">{{ shortDigest(meta?.publishedDigest) }}</span>
      </span>
    </div>
    <div class="muted" style="margin-bottom: 8px">
      CSV 머리글: <span class="mono">deviceId,connector,endpoint,scanIntervalMs,tag,addr,type,engUnit</span>
      (선택 열 <span class="mono">params.{키}</span>는 장치 params, <span class="mono">tagParams.{키}</span>는 태그 params)
    </div>

    <el-alert v-if="errors.length" type="error" :closable="false" class="card" :title="`검증 오류 ${errors.length}건 — 장치·경로별`">
      <el-table :data="issues" size="small" border style="margin-top: 4px">
        <el-table-column label="범위" width="190"><template #default="{ row }"><span class="mono">{{ scopeLabel(row.scope) }}</span></template></el-table-column>
        <el-table-column label="경로" min-width="200"><template #default="{ row }"><span class="mono">{{ row.path }}</span></template></el-table-column>
        <el-table-column prop="message" label="사유" min-width="300" />
      </el-table>
    </el-alert>

    <el-card v-for="sec in packSections" :key="sec.key" shadow="never" class="card" :body-style="{ padding: '10px' }">
      <div class="toolbar">
        <b>{{ sec.title }}</b>
        <span class="muted">{{ sec.hint }} 카탈로그는 D11에서 봅니다.</span>
        <el-tag v-if="reachable === false" size="small" type="warning">미러 불통 — 게시 때 다시 검사</el-tag>
      </div>
      <el-table :data="packsOf(sec.key)" size="small" border :empty-text="sec.key === 'drivers' ? 'drivers 없음' : 'commandLinks 없음 (명령을 받지 않음)'">
        <el-table-column label="이름" width="140"><template #default="{ row }"><span class="mono">{{ row.name }}</span></template></el-table-column>
        <el-table-column label="버전" width="200">
          <template #default="{ row, $index }">
            <el-select :model-value="row.version ?? ''" size="small" :disabled="!canEdit" @change="(v: string) => setPack(sec.key, $index, { version: v || undefined })">
              <el-option :label="`ring 태그 따름 (${cfgRing || 'ring'})`" value="" />
              <el-option v-for="v in catRow(sec.key, row.name)?.versions.filter((x) => x.usable) ?? []" :key="v.version" :label="v.version" :value="v.version" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="카탈로그 (게시 검사에 쓸 버전)" min-width="260">
          <template #default="{ row }">
            <template v-if="catRow(sec.key, row.name)">
              <template v-if="resolvedVersion(sec.key, row)">
                <span class="mono">{{ resolvedVersion(sec.key, row) }}</span>
                <template v-for="v in [catRow(sec.key, row.name)!.versions.find((x) => x.version === resolvedVersion(sec.key, row))]" :key="'v'">
                  <el-tag v-if="!v" size="small" type="danger" style="margin-left: 4px">미러에 없는 버전</el-tag>
                  <el-tag v-else-if="!v.usable" size="small" type="danger" style="margin-left: 4px">쓸 수 없음 (서명·검사)</el-tag>
                  <el-tag v-else-if="!v.hasSchema" size="small" type="danger" style="margin-left: 4px">스키마 없음</el-tag>
                  <el-tag v-else size="small" type="success" style="margin-left: 4px">스키마 있음</el-tag>
                </template>
              </template>
              <el-tag v-else size="small" type="danger">{{ cfgRing }} 태그 없음 — 버전을 고정하세요</el-tag>
            </template>
            <el-tag v-else size="small" type="danger">미러에 없음</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="" width="70">
          <template #default="{ $index }"><el-button size="small" type="danger" link :disabled="!canEdit" @click="removePack(sec.key, $index)">빼기</el-button></template>
        </el-table-column>
      </el-table>
      <div class="toolbar" style="margin-top: 6px">
        <el-select v-model="newPack[sec.key]" size="small" filterable allow-create default-first-option :placeholder="sec.key === 'drivers' ? '드라이버 선택' : '명령 링크 선택'" style="width: 180px" :disabled="!canEdit || isV1">
          <el-option v-for="n in pickable(sec.key)" :key="n" :label="n" :value="n" />
        </el-select>
        <el-button size="small" :disabled="!canEdit || !newPack[sec.key] || isV1" @click="addPack(sec.key)">추가</el-button>
      </div>
    </el-card>

    <el-tabs v-model="tab" @tab-change="onTab">
      <el-tab-pane label="YAML" name="yaml">
        <el-input v-model="yaml" type="textarea" :rows="24" :readonly="!canEdit" spellcheck="false" class="mono" input-style="font-family: ui-monospace, Consolas, monospace; font-size: 12px; white-space: pre; overflow-x: auto" />
      </el-tab-pane>
      <el-tab-pane label="장치·태그 표" name="table" :disabled="isV1">
        <div class="muted" style="margin-bottom: 8px">
          표를 고치면 YAML의 devices 항목이 다시 써집니다. addr 표기와 params 키는 드라이버 팩의 스키마가 정합니다 (D11 상세의 스키마 표).
          명령 화이트리스트(command.whitelist)는 YAML 탭에서 편집하세요.
        </div>
        <el-card v-for="(d, di) in devices" :key="di" shadow="never" class="card" :body-style="{ padding: '10px' }">
          <div class="toolbar">
            <el-input v-model="d.deviceId" size="small" placeholder="deviceId" style="width: 150px" :disabled="!canEdit"><template #prepend>장치</template></el-input>
            <el-select v-model="d.connector" size="small" filterable allow-create default-first-option placeholder="connector" style="width: 120px" :disabled="!canEdit">
              <el-option v-for="c in connectorOptions" :key="c" :label="c" :value="c" />
            </el-select>
            <el-input v-model="d.endpoint" size="small" placeholder="endpoint (예: opc.tcp://10.20.3.13:4840)" style="width: 280px" :disabled="!canEdit" />
            <el-input-number v-model="d.scanIntervalMs" size="small" :min="1" :controls="false" placeholder="scanIntervalMs" style="width: 110px" :disabled="!canEdit" />
            <span class="muted">ms</span>
            <span style="flex: 1" />
            <el-button size="small" type="danger" plain :disabled="!canEdit" @click="removeDevice(di)">장치 삭제</el-button>
          </div>
          <div class="toolbar">
            <el-input :model-value="paramsText(d.params)" size="small" placeholder='params (JSON, 예: {"security": "none"})' style="width: 420px" :disabled="!canEdit"
              @change="(v: string) => setParams(d, v)"><template #prepend>params</template></el-input>
            <el-checkbox :model-value="!!d.command" :disabled="!canEdit" @change="(v: unknown) => toggleCommand(d, !!v)">명령 받음</el-checkbox>
            <template v-if="d.command">
              <el-select v-model="d.command.link" size="small" placeholder="command.link" style="width: 130px" :disabled="!canEdit">
                <el-option v-for="l in linkOptions" :key="l" :label="l" :value="l" />
              </el-select>
              <el-input v-model="d.command.base" size="small" placeholder="command.base" style="width: 220px" :disabled="!canEdit"><template #prepend>base</template></el-input>
              <el-input :model-value="paramsText(d.command.params)" size="small" placeholder="command.params (JSON)" style="width: 220px" :disabled="!canEdit"
                @change="(v: string) => setParams(d.command!, v)" />
              <span v-if="!linkOptions.length" class="muted">위 명령 링크 목록에 먼저 링크를 추가하세요</span>
            </template>
          </div>
          <el-table :data="d.tags" size="small" border empty-text="태그 없음">
            <el-table-column label="tag" min-width="150">
              <template #default="{ row }"><el-input v-model="row.tag" size="small" :disabled="!canEdit" /></template>
            </el-table-column>
            <el-table-column label="addr" min-width="220">
              <template #default="{ row }"><el-input v-model="row.addr" size="small" :disabled="!canEdit" placeholder="팩 스키마의 표기" /></template>
            </el-table-column>
            <el-table-column label="type" width="120">
              <template #default="{ row }">
                <el-select v-model="row.type" size="small" filterable allow-create default-first-option :disabled="!canEdit">
                  <el-option v-for="t in VALUE_TYPES" :key="t" :label="t" :value="t" />
                </el-select>
              </template>
            </el-table-column>
            <el-table-column label="engUnit" width="90">
              <template #default="{ row }"><el-input v-model="row.engUnit" size="small" :disabled="!canEdit" /></template>
            </el-table-column>
            <el-table-column label="params (JSON)" min-width="160">
              <template #default="{ row }"><el-input :model-value="paramsText(row.params)" size="small" :disabled="!canEdit" @change="(v: string) => setParams(row, v)" /></template>
            </el-table-column>
            <el-table-column label="" width="70">
              <template #default="{ $index }"><el-button size="small" type="danger" link :disabled="!canEdit" @click="d.tags.splice($index, 1)">삭제</el-button></template>
            </el-table-column>
          </el-table>
          <el-button size="small" style="margin-top: 6px" :disabled="!canEdit" @click="d.tags.push({ tag: '', type: 'Float' })">태그 추가</el-button>
        </el-card>
        <el-button :disabled="!canEdit" @click="addDevice">장치 추가</el-button>
      </el-tab-pane>
    </el-tabs>

    <h4>게시 이력</h4>
    <el-table :data="publishes" size="small" border empty-text="게시 이력 없음">
      <el-table-column label="게시 시각" width="170"><template #default="{ row }">{{ fmtTime(row.publishedAt) }}</template></el-table-column>
      <el-table-column prop="publishedBy" label="게시자" width="100" />
      <el-table-column prop="digest" label="다이제스트" min-width="200" show-overflow-tooltip class-name="mono" />
      <el-table-column prop="reference" label="참조" min-width="220" show-overflow-tooltip />
      <el-table-column prop="signatureTag" label="서명 태그" min-width="160" show-overflow-tooltip />
    </el-table>

    <el-dialog v-model="mig.open" title="2.0으로 변환 — 미리보기" width="80%" top="5vh">
      <template v-if="mig.result">
        <el-alert v-if="!mig.result.changed" type="info" :closable="false" class="card" title="이미 iiot/v2 설정이라 바꿀 것이 없습니다" />
        <el-alert v-if="mig.result.problems.length" type="error" :closable="false" class="card" :title="`변환 실패 ${mig.result.problems.length}건 — 사람이 고쳐야 합니다 (저장하지 않음)`">
          <ul style="margin: 4px 0; padding-left: 18px"><li v-for="(p, i) in mig.result.problems" :key="i" class="mono">{{ p }}</li></ul>
        </el-alert>
        <el-alert v-else-if="mig.result.changed" type="success" :closable="false" class="card" title="변환 실패 항목 없음" />
        <el-alert v-if="mig.result.validation && !mig.result.validation.valid" type="warning" :closable="false" class="card"
          :title="`변환 결과의 검증 오류 ${mig.result.validation.errors.length}건 (저장은 되지만 고치기 전에는 게시할 수 없습니다)`">
          <ul style="margin: 4px 0; padding-left: 18px"><li v-for="(e, i) in mig.result.validation.errors" :key="i" class="mono">{{ e }}</li></ul>
        </el-alert>
        <pre class="mono" style="background: #f9fafb; padding: 8px; font-size: 12px; max-height: 50vh; overflow: auto">{{ mig.result.yaml }}</pre>
      </template>
      <template #footer>
        <el-button @click="mig.open = false">닫기</el-button>
        <el-button :disabled="!mig.result?.changed" @click="migrateToEditor">편집기로 가져오기</el-button>
        <el-button type="primary" :disabled="!canEdit || !mig.result?.changed || !!mig.result?.problems.length" :loading="busy === 'migrate-apply'" @click="migrateApply">변환 결과 저장</el-button>
      </template>
    </el-dialog>
  </div>
</template>
