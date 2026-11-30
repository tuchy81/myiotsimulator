// 제어 API (스펙 01 §8). 상대 경로 /api 로 부른다.
async function req(method: string, url: string, body?: unknown): Promise<any> {
  const r = await fetch(url, {
    method,
    headers: body !== undefined ? { 'Content-Type': 'application/json' } : {},
    body: body !== undefined ? JSON.stringify(body) : undefined,
  })
  if (!r.ok) {
    let msg = `${r.status} ${r.statusText}`
    try {
      const j = await r.json()
      msg = j.error || j.message || msg
    } catch {
      /* 본문 없음 */
    }
    throw new Error(msg)
  }
  return r.status === 204 ? null : r.json()
}

const enc = encodeURIComponent

export const api = {
  info: () => req('GET', '/api/info'),
  plcs: () => req('GET', '/api/plcs'),
  tags: (plc: string) => req('GET', `/api/plcs/${enc(plc)}/tags`),
  trend: (plc: string, tag: string) => req('GET', `/api/plcs/${enc(plc)}/tags/${enc(tag)}/trend`),
  setModel: (plc: string, tag: string, model: unknown) => req('PUT', `/api/plcs/${enc(plc)}/tags/${enc(tag)}/model`, model),
  setValue: (plc: string, tag: string, value: unknown) => req('PUT', `/api/plcs/${enc(plc)}/tags/${enc(tag)}/value`, { value }),
  releaseValue: (plc: string, tag: string) => req('DELETE', `/api/plcs/${enc(plc)}/tags/${enc(tag)}/value`),
  commandArea: (plc: string) => req('GET', `/api/plcs/${enc(plc)}/command`),
  testCommand: (plc: string, body: unknown) => req('POST', `/api/plcs/${enc(plc)}/command/test`, body),
  commands: (plc?: string) => req('GET', '/api/commands' + (plc ? `?plc=${enc(plc)}` : '')),
  faults: () => req('GET', '/api/faults'),
  startFault: (f: unknown) => req('POST', '/api/faults', f),
  stopFault: (id: string) => req('DELETE', `/api/faults/${enc(id)}`),
  scenarios: () => req('GET', '/api/scenarios'),
  runScenario: (name: string, speed: number) => req('POST', `/api/scenarios/${enc(name)}/run?speed=${speed}`),
  runs: () => req('GET', '/api/scenarios/runs'),
  run: (id: string) => req('GET', `/api/scenarios/runs/${enc(id)}`),
  cancelRun: (id: string) => req('DELETE', `/api/scenarios/runs/${enc(id)}`),
}

export function fmtTime(iso?: string | null): string {
  if (!iso) return '-'
  const d = new Date(iso)
  const p = (n: number, w = 2) => String(n).padStart(w, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${p(d.getMilliseconds(), 3)}`
}

export function fmtValue(v: unknown): string {
  if (v === null || v === undefined) return '-'
  if (typeof v === 'number') return Number.isInteger(v) ? String(v) : v.toFixed(3)
  return String(v)
}
