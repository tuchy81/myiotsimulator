import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 개발 서버에서는 /api 와 /actuator 를 시뮬레이터(8090)로 넘긴다.
export default defineConfig({
  plugins: [vue()],
  build: { chunkSizeWarningLimit: 2000 },
  server: {
    port: 5190,
    proxy: {
      '/api': 'http://localhost:8090',
      '/actuator': 'http://localhost:8090',
    },
  },
})
