import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

export default defineConfig({
  plugins: [react()],
  resolve: {
    dedupe: ['react', 'react-dom', '@mantine/core', '@mantine/hooks', '@mantine/notifications', '@tanstack/react-query', 'react-router-dom'],
  },
  server: {
    port: 3001,
    proxy: { '/api': { target: 'http://localhost:8090', changeOrigin: true } },
  },
  build: { chunkSizeWarningLimit: 2000 },
});
