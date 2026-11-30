<template>
  <!-- 60초 추세 (1초 간격). 한 계열이라 범례 없이 축 눈금만 둔다. -->
  <svg :viewBox="`0 0 ${W} ${H}`" class="trend" role="img" :aria-label="`최근 60초 추세, 최소 ${lo}, 최대 ${hi}`">
    <line v-for="g in grid" :key="g.y" :x1="PL" :x2="W - PR" :y1="g.y" :y2="g.y" class="grid" />
    <text v-for="g in grid" :key="'t' + g.y" :x="PL - 6" :y="g.y + 4" text-anchor="end" class="tick">{{ g.label }}</text>
    <text :x="PL" :y="H - 6" class="tick">-60초</text>
    <text :x="W - PR" :y="H - 6" text-anchor="end" class="tick">지금</text>
    <polyline v-if="path" :points="path" class="line" />
    <circle v-if="last" :cx="last.x" :cy="last.y" r="3.5" class="dot" />
    <text v-if="!path" :x="W / 2" :y="H / 2" text-anchor="middle" class="tick">표시할 숫자 값이 없습니다</text>
  </svg>
</template>

<script setup lang="ts">
import { computed } from 'vue'

const props = defineProps<{ points: { t: number; v: number | null }[] }>()
const W = 560, H = 190, PL = 62, PR = 12, PT = 12, PB = 26

const nums = computed(() => props.points.filter((p) => typeof p.v === 'number') as { t: number; v: number }[])
const range = computed(() => {
  if (!nums.value.length) return { min: 0, max: 1 }
  let min = Math.min(...nums.value.map((p) => p.v))
  let max = Math.max(...nums.value.map((p) => p.v))
  if (min === max) { min -= 1; max += 1 }
  const pad = (max - min) * 0.08
  return { min: min - pad, max: max + pad }
})
const fmt = (v: number) => (Math.abs(v) >= 1000 ? v.toFixed(0) : Math.abs(v) >= 10 ? v.toFixed(1) : v.toFixed(2))
const lo = computed(() => fmt(range.value.min))
const hi = computed(() => fmt(range.value.max))
const y = (v: number) => PT + (H - PT - PB) * (1 - (v - range.value.min) / (range.value.max - range.value.min))
const grid = computed(() => [0, 0.5, 1].map((f) => {
  const v = range.value.min + (range.value.max - range.value.min) * f
  return { y: y(v), label: fmt(v) }
}))
const coords = computed(() => {
  if (!nums.value.length) return []
  const end = nums.value[nums.value.length - 1].t
  return nums.value.map((p) => ({ x: PL + (W - PL - PR) * (1 - Math.min(60000, end - p.t) / 60000), y: y(p.v) }))
})
const path = computed(() => (coords.value.length > 1 ? coords.value.map((c) => `${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(' ') : ''))
const last = computed(() => coords.value[coords.value.length - 1])
</script>

<style scoped>
.trend { width: 100%; height: auto; background: #fff; border: 1px solid #ebeef5; border-radius: 4px; }
.grid { stroke: #ebeef5; stroke-width: 1; }
.tick { fill: #606266; font-size: 11px; }
.line { fill: none; stroke: #2a78d6; stroke-width: 2; stroke-linejoin: round; }
.dot { fill: #2a78d6; stroke: #fff; stroke-width: 1.5; }
</style>
