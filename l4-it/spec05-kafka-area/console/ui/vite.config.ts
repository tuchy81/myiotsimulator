import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 개발 서버: /api 는 콘솔 API 로 넘긴다 (기본 localhost:8080)
export default defineConfig({
  plugins: [vue()],
  server: {
    port: 5173,
    proxy: { '/api': { target: process.env.API_TARGET || 'http://localhost:8080', changeOrigin: true } },
  },
  build: { chunkSizeWarningLimit: 2000 },
})
