<script setup lang="ts">
// 작은 막대 추세 그래프 (의존성 없이 SVG 로 그린다)
import { computed } from 'vue'

const props = defineProps<{ points: { ts: number; value: number | null }[]; height?: number; unit?: string }>()
const h = computed(() => props.height ?? 60)
const max = computed(() => Math.max(1, ...props.points.map((p) => p.value ?? 0)))
const bars = computed(() => {
  const n = props.points.length
  const w = n ? 100 / n : 100
  return props.points.map((p, i) => {
    const v = p.value ?? 0
    const bh = (v / max.value) * (h.value - 14)
    return { x: i * w, w: Math.max(0.4, w * 0.8), y: h.value - bh, h: bh, p }
  })
})
function label(p: { ts: number; value: number | null }) {
  const d = new Date(p.ts)
  const t = `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}:${String(d.getSeconds()).padStart(2, '0')}`
  return `${t} — ${p.value ?? '-'}${props.unit ?? ''}`
}
</script>

<template>
  <div>
    <svg v-if="points.length" :viewBox="`0 0 100 ${h}`" preserveAspectRatio="none" :style="{ width: '100%', height: h + 'px' }">
      <line x1="0" :y1="h" x2="100" :y2="h" stroke="#dcdfe6" stroke-width="0.5" />
      <rect v-for="(b, i) in bars" :key="i" :x="b.x" :y="b.y" :width="b.w" :height="b.h" fill="#409eff">
        <title>{{ label(b.p) }}</title>
      </rect>
    </svg>
    <div v-else class="hint">표본이 아직 없습니다</div>
    <div v-if="points.length" class="hint">최대 {{ max.toLocaleString('ko-KR') }}{{ unit ?? '' }} · 표본 {{ points.length }}개</div>
  </div>
</template>
