<script setup lang="ts">
// 엣지 설정(스펙 00 §8.2 edge-config.yaml) 편집기: YAML 직접 편집 + 장치·태그 표 편집 + CSV 올리기 + 검증·저장·게시
import { computed, nextTick, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { isMap, parseDocument } from 'yaml'
import { api } from '../api'
import { useAuth } from '../auth'
import type { DriverList, DriverRow, EdgeConfig, EdgeDetail, Publish, PublishResult } from '../types'
import { VALUE_TYPES } from '../types'
import { act, confirm, errMsg, fmtTime, readFileText, shortDigest } from '../util'

interface TagCfg { tag?: string; nodeId?: string; address?: string; words?: number; type?: string; engUnit?: string; [k: string]: unknown }
interface DeviceCfg { deviceId?: string; connector?: string; endpoint?: string; scanIntervalMs?: number; tags: TagCfg[]; [k: string]: unknown }

const props = defineProps<{ edge: string }>()
const emit = defineEmits<{ changed: [] }>()
const auth = useAuth()
const base = computed(() => `/edges/${encodeURIComponent(props.edge)}`)

const yaml = ref('')
const savedYaml = ref('')
const meta = ref<EdgeConfig | null>(null)
const valid = ref<boolean | null>(null)
const errors = ref<string[]>([])
const publishes = ref<Publish[]>([])
const tab = ref<'yaml' | 'table'>('yaml')
const devices = ref<DeviceCfg[]>([])
const parseError = ref('')
const busy = ref('')
const loading = ref(false)
let suppress = false

const dirty = computed(() => yaml.value !== savedYaml.value)
const canEdit = computed(() => auth.can('operator'))

function setResult(r: { valid: boolean; errors?: string[] | null }) {
  valid.value = r.valid
  errors.value = r.errors ?? []
}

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

// ── 드라이버 선택 (B05 (4), D11 카탈로그): yaml의 drivers[]를 직접 고친다 ──
interface DriverCfg { name: string; version?: string; allowWrite?: boolean }
const catalog = ref<DriverList | null>(null)
const newDriver = ref('')
async function loadCatalog() {
  try {
    catalog.value = await api.get<DriverList>('/drivers')
  } catch {
    catalog.value = null // 미러 불통: 선택 목록 없이 이름을 직접 적는다 (게시 때 다시 검사)
  }
}
loadCatalog()
const BUILTIN = ['opcua', 'modbus', 'lora']
function catRow(name: string): DriverRow | undefined {
  return catalog.value?.drivers.find((d) => d.name === name)
}
const cfgDrivers = computed<DriverCfg[]>(() => {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length) return []
  const js = (doc.toJS() ?? {}) as { drivers?: unknown }
  return Array.isArray(js.drivers) ? (js.drivers as DriverCfg[]).filter((d) => d && typeof d.name === 'string') : []
})
const legacyProfiles = computed<string[]>(() => {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length) return []
  const p = ((doc.toJS() ?? {}) as { profiles?: unknown }).profiles
  return Array.isArray(p) ? (p as string[]).filter((x) => typeof x === 'string' && x.startsWith('conn-')).map((x) => x.slice(5)) : []
})
const connectorOptions = computed(() => Array.from(new Set([...cfgDrivers.value.map((d) => d.name), ...legacyProfiles.value, 'vendor'])))
const pickable = computed(() => {
  const used = new Set(cfgDrivers.value.map((d) => d.name))
  const names = new Set<string>([...BUILTIN, ...(catalog.value?.drivers.filter((d) => d.latest).map((d) => d.name) ?? [])])
  return Array.from(names).filter((n) => !used.has(n)).sort()
})
function canWrite(name: string): boolean {
  const r = catRow(name)
  const v = r?.versions.find((x) => x.usable)
  return v ? (v.capabilities ?? []).includes('write') : BUILTIN.includes(name)
}
function writeDrivers(list: DriverCfg[]) {
  const doc = parseDocument(yaml.value)
  if (doc.errors.length) {
    ElMessage.error('YAML 문법 오류를 먼저 고치세요: ' + doc.errors[0].message)
    return
  }
  if (!isMap(doc.contents)) doc.contents = doc.createNode({}) as unknown as typeof doc.contents
  const clean = list.map((d) => {
    const o: DriverCfg = { name: d.name }
    if (d.version) o.version = d.version
    if (d.allowWrite) o.allowWrite = true
    return o
  })
  if (clean.length) doc.set('drivers', doc.createNode(clean))
  else doc.delete('drivers')
  yaml.value = doc.toString()
  if (tab.value === 'table') yamlToDevices()
}
function addDriver() {
  const n = newDriver.value.trim()
  if (!n) return
  writeDrivers([...cfgDrivers.value, { name: n }])
  newDriver.value = ''
}
function setDriver(i: number, patch: Partial<DriverCfg>) {
  const list = cfgDrivers.value.map((d) => ({ ...d }))
  Object.assign(list[i], patch)
  writeDrivers(list)
}
function removeDriver(i: number) {
  const list = cfgDrivers.value.map((d) => ({ ...d }))
  list.splice(i, 1)
  writeDrivers(list)
}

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
  for (const [k, v] of Object.entries(o)) if (v !== '' && v !== null && v !== undefined) out[k] = v
  return out as T
}

function devicesToYaml() {
  const doc = parseDocument(yaml.value)
  if (!isMap(doc.contents)) doc.contents = doc.createNode({}) as unknown as typeof doc.contents
  const list = devices.value.map((d) => ({ ...clean(d), tags: d.tags.map((t) => clean(t)) }))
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
  devices.value.push({ deviceId: '', connector: 'opcua', endpoint: '', scanIntervalMs: 1000, tags: [] })
}
async function removeDevice(i: number) {
  if (await confirm(`장치 ${devices.value[i].deviceId || i + 1}와 태그를 모두 지울까요?`)) devices.value.splice(i, 1)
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
  const r = await act(() => api.post<{ valid: boolean; errors: string[] }>(base.value + '/config/validate', { yaml: yaml.value }))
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
  }
}

defineExpose({ dirty })
</script>

<template>
  <div v-loading="loading">
    <div class="toolbar">
      <el-upload :show-file-list="false" accept=".csv,text/csv" :before-upload="importCsv" :disabled="!canEdit">
        <el-button :disabled="!canEdit" :loading="busy === 'csv'">CSV 업로드</el-button>
      </el-upload>
      <el-button :disabled="!canEdit" :loading="busy === 'validate'" @click="validate">검증</el-button>
      <el-button type="primary" :disabled="!canEdit" :loading="busy === 'save'" @click="save">저장</el-button>
      <el-button type="success" :disabled="!canEdit" :loading="busy === 'publish'" @click="publish">게시</el-button>
      <el-tag v-if="dirty" type="warning" size="small">저장 안 됨</el-tag>
      <el-tag v-if="valid !== null" :type="valid ? 'success' : 'danger'" size="small">{{ valid ? '검증 통과' : '검증 오류' }}</el-tag>
      <span class="muted">
        저장 {{ fmtTime(meta?.updatedAt) }} {{ meta?.updatedBy ?? '' }} · 게시 {{ fmtTime(meta?.publishedAt) }}
        <span class="mono" :title="meta?.publishedDigest ?? ''">{{ shortDigest(meta?.publishedDigest) }}</span>
      </span>
    </div>
    <div class="muted" style="margin-bottom: 8px">
      CSV 머리글: <span class="mono">deviceId,connector,endpoint,scanIntervalMs,tag,nodeId,address,words,type,engUnit</span>
    </div>

    <el-alert v-if="errors.length" type="error" :closable="false" class="card" :title="`검증 오류 ${errors.length}건`">
      <ul style="margin: 4px 0; padding-left: 18px">
        <li v-for="(e, i) in errors" :key="i">{{ e }}</li>
      </ul>
    </el-alert>

    <el-card shadow="never" class="card" :body-style="{ padding: '10px' }">
      <div class="toolbar">
        <b>드라이버</b>
        <span class="muted">장치의 connector는 아래 목록(또는 profiles의 conn-*) 중 하나여야 게시됩니다 (S4-25). 카탈로그는 D11에서 봅니다.</span>
        <el-tag v-if="catalog && !catalog.reachable" size="small" type="warning">미러 불통 — 게시 때 다시 검사</el-tag>
      </div>
      <el-table :data="cfgDrivers" size="small" border empty-text="drivers 없음 (profiles의 conn-*만 쓰는 이전 형식)">
        <el-table-column label="이름" width="140">
          <template #default="{ row }">
            <span class="mono">{{ row.name }}</span>
            <el-tag v-if="BUILTIN.includes(row.name)" size="small" type="info" style="margin-left: 4px">내장</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="버전" width="200">
          <template #default="{ row, $index }">
            <el-select :model-value="row.version ?? ''" size="small" :disabled="!canEdit" @change="(v: string) => setDriver($index, { version: v || undefined })">
              <el-option label="ring 태그 따름" value="" />
              <el-option v-for="v in catRow(row.name)?.versions.filter((x) => x.usable) ?? []" :key="v.version" :label="v.version" :value="v.version" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="쓰기 허용" width="110">
          <template #default="{ row, $index }">
            <el-checkbox :model-value="!!row.allowWrite" :disabled="!canEdit || (!row.allowWrite && !canWrite(row.name))"
              :title="canWrite(row.name) ? '' : '팩이 write 권한을 선언하지 않았습니다'" @change="(v: unknown) => setDriver($index, { allowWrite: !!v })" />
          </template>
        </el-table-column>
        <el-table-column label="카탈로그" min-width="200">
          <template #default="{ row }">
            <template v-if="catRow(row.name)">
              <span v-if="catRow(row.name)!.latest">최신 {{ catRow(row.name)!.latest }} · {{ catRow(row.name)!.versions.find((x) => x.usable)?.capabilities?.join(', ') }}</span>
              <el-tag v-else size="small" type="danger">서명·검사를 통과한 버전 없음</el-tag>
            </template>
            <span v-else-if="BUILTIN.includes(row.name)" class="muted">내장 (미러에 팩 없음)</span>
            <el-tag v-else size="small" type="danger">미러에 없음</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="" width="70">
          <template #default="{ $index }"><el-button size="small" type="danger" link :disabled="!canEdit" @click="removeDriver($index)">빼기</el-button></template>
        </el-table-column>
      </el-table>
      <div class="toolbar" style="margin-top: 6px">
        <el-select v-model="newDriver" size="small" filterable allow-create default-first-option placeholder="드라이버 선택" style="width: 180px" :disabled="!canEdit">
          <el-option v-for="n in pickable" :key="n" :label="n" :value="n" />
        </el-select>
        <el-button size="small" :disabled="!canEdit || !newDriver" @click="addDriver">추가</el-button>
        <span v-if="legacyProfiles.length" class="muted">profiles의 conn-*: {{ legacyProfiles.join(', ') }} (drivers와 같은 뜻으로 읽음)</span>
      </div>
    </el-card>

    <el-tabs v-model="tab" @tab-change="onTab">
      <el-tab-pane label="YAML" name="yaml">
        <el-input v-model="yaml" type="textarea" :rows="24" :readonly="!canEdit" spellcheck="false" class="mono" input-style="font-family: ui-monospace, Consolas, monospace; font-size: 12px; white-space: pre; overflow-x: auto" />
      </el-tab-pane>
      <el-tab-pane label="장치·태그 표" name="table">
        <div class="muted" style="margin-bottom: 8px">표를 고치면 YAML의 devices 항목이 다시 써집니다. 장치의 command(명령 화이트리스트) 같은 나머지 항목은 YAML 탭에서 편집하세요.</div>
        <el-card v-for="(d, di) in devices" :key="di" shadow="never" class="card" :body-style="{ padding: '10px' }">
          <div class="toolbar">
            <el-input v-model="d.deviceId" size="small" placeholder="deviceId" style="width: 150px" :disabled="!canEdit"><template #prepend>장치</template></el-input>
            <el-select v-model="d.connector" size="small" filterable allow-create default-first-option placeholder="connector" style="width: 120px" :disabled="!canEdit">
              <el-option v-for="c in connectorOptions" :key="c" :label="c" :value="c" />
            </el-select>
            <el-input v-model="d.endpoint" size="small" placeholder="endpoint (예: opc.tcp://10.20.3.13:4840)" style="width: 300px" :disabled="!canEdit" />
            <el-input-number v-model="d.scanIntervalMs" size="small" :min="1" :controls="false" placeholder="scanIntervalMs" style="width: 120px" :disabled="!canEdit" />
            <span class="muted">ms</span>
            <span style="flex: 1" />
            <el-button size="small" type="danger" plain :disabled="!canEdit" @click="removeDevice(di)">장치 삭제</el-button>
          </div>
          <el-table :data="d.tags" size="small" border empty-text="태그 없음">
            <el-table-column label="tag" min-width="150">
              <template #default="{ row }"><el-input v-model="row.tag" size="small" :disabled="!canEdit" /></template>
            </el-table-column>
            <el-table-column label="nodeId (OPC UA)" min-width="220">
              <template #default="{ row }"><el-input v-model="row.nodeId" size="small" :disabled="!canEdit" /></template>
            </el-table-column>
            <el-table-column label="address (Modbus)" width="140">
              <template #default="{ row }"><el-input v-model="row.address" size="small" :disabled="!canEdit" /></template>
            </el-table-column>
            <el-table-column label="words" width="80">
              <template #default="{ row }"><el-input-number v-model="row.words" size="small" :min="1" :controls="false" style="width: 100%" :disabled="!canEdit" /></template>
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
  </div>
</template>
