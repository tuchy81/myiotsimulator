import { defineStore } from 'pinia'
import { api } from './api'

// 화면들이 같이 쓰는 가상 PLC 목록과 선택한 PLC
export const useSimStore = defineStore('sim', {
  state: () => ({
    plcs: [] as any[],
    selected: '' as string,
    error: '' as string,
  }),
  actions: {
    async loadPlcs() {
      try {
        this.plcs = await api.plcs()
        this.error = ''
        if (!this.selected && this.plcs.length) this.selected = this.plcs[0].deviceId
      } catch (e: any) {
        this.error = e.message
      }
    },
  },
})

/** 화면이 떠 있는 동안 주기적으로 부른다. 돌려준 함수를 onUnmounted 에서 부른다. */
export function poll(fn: () => void | Promise<void>, ms: number): () => void {
  let stopped = false
  let timer: number | undefined
  const tick = async () => {
    if (stopped) return
    try {
      await fn()
    } catch {
      /* 다음 주기에 다시 */
    }
    if (!stopped) timer = window.setTimeout(tick, ms)
  }
  tick()
  return () => {
    stopped = true
    if (timer) window.clearTimeout(timer)
  }
}
