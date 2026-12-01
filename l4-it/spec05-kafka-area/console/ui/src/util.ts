import { ElMessage, ElMessageBox } from 'element-plus'
import { ApiError } from './api'

export function fmtTime(v: number | string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '-'
  const d = new Date(v)
  if (isNaN(d.getTime())) return String(v)
  const p = (n: number, w = 2) => String(n).padStart(w, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

export function fmtTimeMs(v: number | null | undefined): string {
  if (v === null || v === undefined) return '-'
  return fmtTime(v) + '.' + String(new Date(v).getMilliseconds()).padStart(3, '0')
}

export function fmtAgo(v: number | string | null | undefined): string {
  if (v === null || v === undefined || v === '') return '-'
  const s = Math.max(0, Math.floor((Date.now() - new Date(v).getTime()) / 1000))
  if (s < 60) return `${s}초 전`
  if (s < 3600) return `${Math.floor(s / 60)}분 전`
  if (s < 86400) return `${Math.floor(s / 3600)}시간 전`
  return `${Math.floor(s / 86400)}일 전`
}

export function fmtBytes(n: number | null | undefined): string {
  if (n === null || n === undefined) return '-'
  const u = ['B', 'KB', 'MB', 'GB', 'TB']
  let i = 0
  let v = n
  while (v >= 1024 && i < u.length - 1) {
    v /= 1024
    i++
  }
  return (i === 0 ? v : v.toFixed(1)) + ' ' + u[i]
}

export function fmtNum(n: number | null | undefined): string {
  return n === null || n === undefined ? '-' : Number(n).toLocaleString('ko-KR')
}

export function fmtRetention(ms: number | null | undefined): string {
  if (ms === null || ms === undefined) return '-'
  if (ms < 0) return '무제한'
  const d = ms / 86400000
  if (d >= 1 && Number.isInteger(d)) return d + '일'
  const h = ms / 3600000
  return h >= 1 ? h.toFixed(1) + '시간' : Math.round(ms / 60000) + '분'
}

export function fmtSeconds(s: number | null | undefined): string {
  if (s === null || s === undefined) return '-'
  if (s < 60) return s + '초'
  if (s < 3600) return Math.floor(s / 60) + '분 ' + (s % 60) + '초'
  return Math.floor(s / 3600) + '시간 ' + Math.floor((s % 3600) / 60) + '분'
}

export function showError(e: unknown) {
  ElMessage.error({ message: e instanceof Error ? e.message : String(e), duration: 6000, showClose: true })
}

export function pretty(v: unknown): string {
  if (typeof v === 'string') {
    try {
      return JSON.stringify(JSON.parse(v), null, 2)
    } catch {
      return v
    }
  }
  return JSON.stringify(v, null, 2)
}

export function download(name: string, content: string, type = 'application/json') {
  const a = document.createElement('a')
  a.href = URL.createObjectURL(new Blob([content], { type }))
  a.download = name
  a.click()
  URL.revokeObjectURL(a.href)
}

export const driftKindLabel: Record<string, string> = {
  MISSING: '없음',
  CONFIG_DIFF: '설정 다름',
  PARTITION_INCREASE: '파티션 부족',
  PARTITION_EXCEEDS: '파티션 초과',
  RF_DIFF: '복제 계수 다름',
  EXTRA: '카탈로그 밖',
}

export function aclResource(r: any): string {
  return `${r.resourceType}:${r.patternType === 'PREFIXED' ? r.resourceName + '*' : r.resourceName}`
}

// ---- v1.1 운영 조작 (스펙 05 §6.6): 사유 입력 → 영향 범위 확인 → 실행 ----

/** 사유(필수)와, 필요하면 승인자를 묻는다. 취소하면 null. */
export async function askReason(title: string, needApprover = false): Promise<{ reason: string; approver?: string } | null> {
  try {
    const r = await ElMessageBox.prompt('사유를 입력하세요 (감사 기록에 남습니다)', title, {
      confirmButtonText: '다음',
      cancelButtonText: '취소',
      inputValidator: (v: string) => (v && v.trim() ? true : '사유는 필수입니다'),
    })
    const reason = String(r.value).trim()
    if (!needApprover) return { reason }
    const a = await ElMessageBox.prompt('승인자를 입력하세요 (요청자와 다른 사람)', title, {
      confirmButtonText: '다음',
      cancelButtonText: '취소',
      inputValidator: (v: string) => (v && v.trim() ? true : '승인자는 필수입니다'),
    })
    return { reason, approver: String(a.value).trim() }
  } catch {
    return null
  }
}

/**
 * 두 번 확인하는 조작. run(undefined) 이 409 CONFIRM_REQUIRED 로 영향 범위와 토큰을 돌려주면
 * 영향을 보여주고, 확인을 받으면 run(token) 으로 실행한다. 취소하면 null.
 */
export async function confirmed<T = any>(title: string, run: (token?: string) => Promise<T>, describe?: (impact: any) => string): Promise<T | null> {
  try {
    return await run(undefined)
  } catch (e) {
    if (!(e instanceof ApiError) || e.code !== 'CONFIRM_REQUIRED') throw e
    const impact = e.data?.impact
    try {
      await ElMessageBox.confirm((describe ? describe(impact) + '\n\n' : '') + JSON.stringify(impact, null, 2), title + ' — 영향 확인', {
        confirmButtonText: '실행',
        cancelButtonText: '취소',
        type: 'warning',
        customStyle: { maxWidth: '760px', whiteSpace: 'pre-wrap', fontFamily: 'ui-monospace, monospace', fontSize: '12px' } as any,
      })
    } catch {
      return null
    }
    return await run(e.data?.confirmToken)
  }
}

export function fmtDays(d: number | null | undefined): string {
  if (d === null || d === undefined) return '-'
  return d < 0 ? `만료 (${-d}일 지남)` : `${d}일 남음`
}

export const certStateType: Record<string, string> = { OK: 'success', WARN: 'warning', EXPIRED: 'danger', UNKNOWN: 'info' }
