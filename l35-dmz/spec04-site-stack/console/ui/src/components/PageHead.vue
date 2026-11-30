<script setup lang="ts">
// 화면 제목 줄 + 조회 실패 알림
defineProps<{ title: string; error?: string }>()
</script>

<template>
  <div class="page-title">
    <h2>{{ title }}</h2>
    <span class="spacer" />
    <slot />
  </div>
  <el-alert v-if="error" :title="'조회 실패: ' + error" type="error" :closable="false" show-icon class="card" />
</template>
