import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

// Dev proxies:
//   /api    -> orchestrator-core REST API (default http://127.0.0.1:8080)
//   /smoke  -> url-shortener service      (default http://127.0.0.1:8081)
export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://127.0.0.1:8080',
        changeOrigin: true,
      },
      '/smoke': {
        target: 'http://127.0.0.1:8081',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/smoke/, '') || '/',
      },
    },
  },
});
