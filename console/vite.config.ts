import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// base 固定为 /console/：产物要挂到控制面同一个端口下的子路径，
// 与 /api/v1（机器凭据）和 /console/api（会话）共用一个 origin，避免额外 CORS 配置。
export default defineConfig({
  plugins: [vue()],
  base: '/console/',
  build: {
    outDir: 'dist',
    emptyOutDir: true
  },
  server: {
    port: 5174,
    proxy: {
      '/console/api': {
        target: 'http://127.0.0.1:18080',
        changeOrigin: true
      }
    }
  }
})
