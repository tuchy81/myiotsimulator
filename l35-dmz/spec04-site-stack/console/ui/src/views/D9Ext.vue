<script setup lang="ts">
import { reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '../api'
import { useAuth } from '../auth'
import PageHead from '../components/PageHead.vue'
import StatusTag from '../components/StatusTag.vue'
import type { ExtSource, ExtStatus, Mapping } from '../types'
import { VALUE_TYPES } from '../types'
import { act, confirm, fmtTime, usePolling } from '../util'

const auth = useAuth()
const sources = ref<ExtSource[]>([])
const status = ref<ExtStatus | null>(null)
const { error, refresh } = usePolling(async () => {
  const [s, st] = await Promise.all([api.get<ExtSource[]>('/ext/sources'), api.get<ExtStatus>('/ext/status')])
  sources.value = s
  status.value = st
})

const form = reactive({ open: false, edit: false, busy: false, name: '', password: '', deviceId: 'DEV-01', enabled: true, mapping: [] as Mapping[] })
function openCreate() {
  Object.assign(form, { open: true, edit: false, name: '', password: '', deviceId: 'DEV-01', enabled: true, mapping: [{ path: '$.', tag: '', type: 'Float', engUnit: '' }] })
}
function openEdit(s: ExtSource) {
  Object.assign(form, { open: true, edit: true, name: s.name, password: '', deviceId: s.deviceId, enabled: s.enabled, mapping: (s.mapping ?? []).map((m) => ({ ...m, engUnit: m.engUnit ?? '' })) })
}
async function submit() {
  const mapping = form.mapping.map((m) => ({ path: m.path.trim(), tag: m.tag.trim(), type: m.type, engUnit: (m.engUnit ?? '').trim() }))
  if (mapping.some((m) => !m.path || !m.tag)) {
    ElMessage.error('매핑의 경로와 태그를 모두 채우세요')
    return
  }
  form.busy = true
  const r = form.edit
    ? await act(() => api.put<ExtSource>(`/ext/sources/${encodeURIComponent(form.name)}`, {
        enabled: form.enabled, deviceId: form.deviceId, mapping, ...(form.password ? { password: form.password } : {}),
      }), '수정했습니다')
    : await act(() => api.post<ExtSource>('/ext/sources', { name: form.name.trim(), password: form.password, deviceId: form.deviceId, mapping }), '소스를 등록했습니다')
  form.busy = false
  if (r) {
    form.open = false
    refresh()
  }
}
async function toggle(s: ExtSource) {
  // 중지: 계정 접속을 막고(EMQX banned) 붙어 있는 세션을 끊는다. 다시 사용하면 풀린다 (점검 B-17)
  const msg = s.enabled
    ? `${s.name} 소스를 중지할까요? ${s.username} 계정의 접속을 막고, 붙어 있는 세션을 끊습니다. 계정과 비밀번호는 남습니다.`
    : `${s.name} 소스를 다시 사용할까요? ${s.username} 계정의 접속 금지를 풉니다.`
  if (!(await confirm(msg))) return
  await act(() => api.put<ExtSource>(`/ext/sources/${encodeURIComponent(s.name)}`, { enabled: !s.enabled, deviceId: s.deviceId, mapping: s.mapping }), s.enabled ? '중지했습니다' : '사용으로 바꿨습니다')
  refresh()
}
async function remove(s: ExtSource) {
  if (!(await confirm(`${s.name} 소스와 브로커 계정(${s.username})을 삭제할까요?`))) return
  await act(() => api.del(`/ext/sources/${encodeURIComponent(s.name)}`), '삭제했습니다')
  refresh()
}
</script>

<template>
  <PageHead title="D9 예외 소스" :error="error">
    <el-button type="primary" :disabled="!auth.can('admin')" @click="openCreate">소스 등록</el-button>
  </PageHead>

  <el-card class="card" shadow="never">
    <template #header><span class="card-title">소스</span></template>
    <el-table :data="sources" size="small" border empty-text="등록된 예외 소스가 없습니다">
      <el-table-column type="expand">
        <template #default="{ row }">
          <div style="padding: 4px 48px">
            <el-table :data="row.mapping ?? []" size="small" empty-text="매핑 없음">
              <el-table-column prop="path" label="경로 (JSONPath)" />
              <el-table-column prop="tag" label="태그" />
              <el-table-column prop="type" label="형식" width="100" />
              <el-table-column prop="engUnit" label="단위" width="100" />
            </el-table>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="이름" width="120" />
      <el-table-column prop="username" label="ext 계정" width="140" />
      <el-table-column prop="prefix" label="접두어" min-width="180" class-name="mono" />
      <el-table-column prop="virtualEdge" label="가상 엣지" width="150" />
      <el-table-column prop="deviceId" label="장치" width="100" />
      <el-table-column label="매핑" width="70"><template #default="{ row }">{{ row.mapping?.length ?? 0 }}</template></el-table-column>
      <el-table-column label="상태" width="80"><template #default="{ row }"><StatusTag :ok="row.enabled" yes="사용" no="중지" /></template></el-table-column>
      <el-table-column label="등록" width="170"><template #default="{ row }">{{ fmtTime(row.createdAt) }}</template></el-table-column>
      <el-table-column label="동작" width="230">
        <template #default="{ row }">
          <div class="actions">
            <el-button size="small" :disabled="!auth.can('admin')" @click="openEdit(row)">편집</el-button>
            <el-button size="small" :disabled="!auth.can('admin')" @click="toggle(row)">{{ row.enabled ? '중지' : '사용' }}</el-button>
            <el-button size="small" type="danger" plain :disabled="!auth.can('admin')" @click="remove(row)">삭제</el-button>
          </div>
        </template>
      </el-table-column>
    </el-table>
  </el-card>

  <el-card class="card" shadow="never">
    <template #header>
      <span class="card-title">어댑터 상태</span>
      <span v-if="status" style="margin-left: 8px">
        <StatusTag :ok="status.reachable" yes="어댑터 연결됨" no="어댑터 연결 안 됨" />
        <template v-if="status.reachable">
          <StatusTag :ok="status.mqttConnected ?? null" yes="MQTT 연결됨" no="MQTT 끊김" style="margin-left: 4px" />
          <StatusTag :ok="status.stateOnline ?? null" yes="STATE 온라인" no="STATE 오프라인" style="margin-left: 4px" />
        </template>
        <span v-if="status.message" class="muted"> {{ status.message }}</span>
      </span>
    </template>
    <el-table :data="status?.sources ?? []" size="small" border empty-text="어댑터가 처리 중인 소스가 없습니다">
      <el-table-column prop="name" label="이름" width="140" />
      <el-table-column prop="virtualEdge" label="가상 엣지" width="170" />
      <el-table-column label="마지막 메시지" width="170"><template #default="{ row }">{{ fmtTime(row.lastMessageTs) }}</template></el-table-column>
      <el-table-column prop="received" label="수신" />
      <el-table-column prop="published" label="발행" />
      <el-table-column prop="spooled" label="보관(spool)" />
      <el-table-column prop="errors" label="오류" />
    </el-table>
  </el-card>

  <el-dialog v-model="form.open" :title="form.edit ? `소스 편집 — ${form.name}` : '예외 소스 등록'" width="820px">
    <el-form label-width="110px" size="small">
      <el-form-item label="이름" required>
        <el-input v-model="form.name" :disabled="form.edit" placeholder="예: lora01 (계정 ext-lora01, 접두어 ext/v1/ext-lora01/)" />
      </el-form-item>
      <el-form-item label="비밀번호" :required="!form.edit">
        <el-input v-model="form.password" type="password" show-password autocomplete="new-password" :placeholder="form.edit ? '바꿀 때만 입력' : 'ext 계정 비밀번호'" />
      </el-form-item>
      <el-form-item label="장치 ID"><el-input v-model="form.deviceId" style="width: 220px" /></el-form-item>
      <el-form-item v-if="form.edit" label="사용"><el-switch v-model="form.enabled" /></el-form-item>
      <el-form-item label="매핑">
        <el-table :data="form.mapping" size="small" border empty-text="매핑 없음">
          <el-table-column label="경로 (JSONPath)" min-width="170">
            <template #default="{ row }"><el-input v-model="row.path" size="small" placeholder="$.temp" /></template>
          </el-table-column>
          <el-table-column label="태그" min-width="170">
            <template #default="{ row }"><el-input v-model="row.tag" size="small" placeholder="env/temp" /></template>
          </el-table-column>
          <el-table-column label="형식" width="120">
            <template #default="{ row }">
              <el-select v-model="row.type" size="small"><el-option v-for="t in VALUE_TYPES" :key="t" :label="t" :value="t" /></el-select>
            </template>
          </el-table-column>
          <el-table-column label="단위" width="100">
            <template #default="{ row }"><el-input v-model="row.engUnit" size="small" /></template>
          </el-table-column>
          <el-table-column label="" width="64">
            <template #default="{ $index }"><el-button size="small" type="danger" link @click="form.mapping.splice($index, 1)">삭제</el-button></template>
          </el-table-column>
        </el-table>
        <el-button size="small" style="margin-top: 6px" @click="form.mapping.push({ path: '$.', tag: '', type: 'Float', engUnit: '' })">매핑 추가</el-button>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="form.open = false">취소</el-button>
      <el-button type="primary" :loading="form.busy" :disabled="!auth.can('admin') || !form.name.trim() || (!form.edit && !form.password)" @click="submit">{{ form.edit ? '저장' : '등록' }}</el-button>
    </template>
  </el-dialog>
</template>
