import { onMounted, onUnmounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

const p2 = (n: number) => String(n).padStart(2, '0')

export function fmtTime(ms?: number | null): string {
  if (!ms) return '-'
  const d = new Date(ms)
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())} ${p2(d.getHours())}:${p2(d.getMinutes())}:${p2(d.getSeconds())}`
}

export function fmtDuration(sec?: number | null): string {
  if (sec === null || sec === undefined) return '-'
  const d = Math.floor(sec / 86400)
  const h = Math.floor((sec % 86400) / 3600)
  const m = Math.floor((sec % 3600) / 60)
  if (d > 0) return `${d}일 ${h}시간`
  if (h > 0) return `${h}시간 ${m}분`
  return m > 0 ? `${m}분 ${Math.floor(sec % 60)}초` : `${Math.floor(sec)}초`
}

export function fmtNum(n?: number | null, digits = 1): string {
  if (n === null || n === undefined || Number.isNaN(n)) return '-'
  return Number.isInteger(n) ? n.toLocaleString() : n.toFixed(digits)
}

export function shortDigest(d?: string | null): string {
  if (!d) return '-'
  return d.length > 19 ? d.slice(0, 19) + '…' : d
}

export function errMsg(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

/** 화면이 떠 있는 동안 fn을 주기적으로 부른다. refresh()로 즉시 다시 읽는다. */
export function usePolling(fn: () => Promise<unknown>, ms = 5000) {
  const error = ref('')
  const loading = ref(true)
  let timer: number | undefined
  let busy = false
  let again = false
  async function refresh(): Promise<void> {
    if (busy) {
      again = true
      return
    }
    busy = true
    try {
      await fn()
      error.value = ''
    } catch (e) {
      error.value = errMsg(e)
    } finally {
      busy = false
      loading.value = false
    }
    if (again) {
      again = false
      await refresh()
    }
  }
  onMounted(() => {
    refresh()
    timer = window.setInterval(() => {
      if (!document.hidden) refresh()
    }, ms)
  })
  onUnmounted(() => window.clearInterval(timer))
  return { error, loading, refresh }
}

/** 변경 동작 실행: 성공 시 okMsg, 실패 시 서버 message를 알림으로 보여준다. 실패하면 undefined. */
export async function act<T>(fn: () => Promise<T>, okMsg?: string): Promise<T | undefined> {
  try {
    const r = await fn()
    if (okMsg) ElMessage.success(okMsg)
    return r === undefined || r === null ? (true as unknown as T) : r
  } catch (e) {
    ElMessage.error(errMsg(e))
    return undefined
  }
}

export async function confirm(message: string, title = '확인'): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, { type: 'warning', confirmButtonText: '실행', cancelButtonText: '취소' })
    return true
  } catch {
    return false
  }
}

/** 사유 입력 (필수). 취소하면 null. */
export async function askReason(message: string, title = '사유 입력'): Promise<string | null> {
  try {
    const r = await ElMessageBox.prompt(message, title, {
      type: 'warning', confirmButtonText: '계속', cancelButtonText: '취소', inputPlaceholder: '사유 (감사 기록에 남습니다)',
      inputValidator: (v: string) => (v && v.trim() ? true : '사유를 입력해야 합니다'),
    })
    return String(r.value).trim()
  } catch {
    return null
  }
}

export async function copyText(text: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text)
  } catch {
    const ta = document.createElement('textarea')
    ta.value = text
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    document.body.removeChild(ta)
  }
  ElMessage.success('복사했습니다')
}

export function downloadText(filename: string, text: string, mime = 'application/json') {
  const url = URL.createObjectURL(new Blob([text], { type: mime }))
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}

export function readFileText(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const r = new FileReader()
    r.onload = () => resolve(String(r.result ?? ''))
    r.onerror = () => reject(new Error('파일을 읽을 수 없습니다'))
    r.readAsText(file)
  })
}
