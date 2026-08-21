import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// `/api` 代理到 Java 侧的 dev.sqp.http.ConsoleServer（默认 :8090）。
// 后端没起来时前端仍可完整运行 —— 见 README「Mock 模式」。
export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8090',
        changeOrigin: true,
      },
    },
  },
  build: {
    target: 'es2022',
  },
});
