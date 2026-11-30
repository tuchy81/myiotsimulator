<script setup lang="ts">
// 차트 라이브러리 없이 그리는 작은 추세선
import { computed } from 'vue'

const props = withDefaults(defineProps<{ values: number[]; width?: number; height?: number; color?: string; max?: number }>(), {
  width: 160,
  height: 32,
  color: '#2563eb',
})

const points = computed(() => {
  const v = props.values.filter((x) => typeof x === 'number' && !Number.isNaN(x))
  if (v.length === 0) return ''
  const lo = props.max !== undefined ? 0 : Math.min(...v)
  const hi = props.max !== undefined ? props.max : Math.max(...v)
  const span = hi - lo || 1
  const step = v.length > 1 ? (props.width - 2) / (v.length - 1) : 0
  return v
    .map((x, i) => `${(1 + i * step).toFixed(1)},${(props.height - 2 - ((Math.min(x, hi) - lo) / span) * (props.height - 4)).toFixed(1)}`)
    .join(' ')
})
</script>

<template>
  <svg :width="width" :height="height" style="background: #f9fafb; border: 1px solid #e5e7eb; border-radius: 3px; vertical-align: middle">
    <polyline v-if="points" :points="points" fill="none" :stroke="color" stroke-width="1.5" />
    <text v-else :x="width / 2" :y="height / 2 + 4" text-anchor="middle" font-size="10" fill="#9ca3af">데이터 없음</text>
  </svg>
</template>
