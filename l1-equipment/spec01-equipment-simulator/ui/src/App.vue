<template>
  <el-container class="shell">
    <el-header class="top">
      <div class="brand">설비 시뮬레이터 <span class="sub">스펙 01 · 개발·시험 환경 전용</span></div>
      <el-menu mode="horizontal" :default-active="route.path" router :ellipsis="false" class="menu">
        <el-menu-item index="/plcs">설비 목록</el-menu-item>
        <el-menu-item index="/tags">태그</el-menu-item>
        <el-menu-item index="/faults">장애 주입</el-menu-item>
        <el-menu-item index="/commands">명령 로그</el-menu-item>
        <el-menu-item index="/scenarios">시나리오</el-menu-item>
      </el-menu>
    </el-header>
    <el-main>
      <el-alert v-if="store.error" :title="'시뮬레이터 API에 연결할 수 없습니다: ' + store.error" type="error" :closable="false" style="margin-bottom: 12px" />
      <router-view />
    </el-main>
  </el-container>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted } from 'vue'
import { useRoute } from 'vue-router'
import { poll, useSimStore } from './store'

const route = useRoute()
const store = useSimStore()
let stop = () => {}
onMounted(() => (stop = poll(() => store.loadPlcs(), 2000)))
onUnmounted(() => stop())
</script>

<style>
body { margin: 0; font-family: 'Pretendard', 'Noto Sans KR', 'Malgun Gothic', system-ui, sans-serif; background: #f5f6f8; }
.shell { min-height: 100vh; }
.top { display: flex; align-items: center; gap: 24px; background: #fff; border-bottom: 1px solid #e4e7ed; }
.brand { font-weight: 700; font-size: 17px; white-space: nowrap; }
.brand .sub { font-weight: 400; font-size: 12px; color: #909399; margin-left: 8px; }
.menu { flex: 1; border-bottom: none !important; }
.card { background: #fff; border: 1px solid #e4e7ed; border-radius: 6px; padding: 16px; margin-bottom: 16px; }
.card h3 { margin: 0 0 12px; font-size: 15px; }
.mono { font-family: ui-monospace, 'D2Coding', Consolas, monospace; font-size: 12.5px; }
.muted { color: #909399; font-size: 12px; }
.row { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
</style>
