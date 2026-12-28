import { fileURLToPath, URL } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    // In development Vite serves the SPA and forwards API calls to the backend
    // (the docker compose app on APP_PORT), so the frontend code can use
    // same-origin relative URLs in every environment. In Docker and on AWS the
    // backend serves the built SPA itself.
    proxy: {
      '/api': {
        target: process.env.BACKEND_URL ?? 'http://localhost:8081',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    assetsInlineLimit: 4096,
  },
})
