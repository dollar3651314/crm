/// <reference types="vitest/config" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import names from '../names.json';

// 内部后台（第 0 批骨架）。部署在 /admin/ 下；/api 由 Nginx 转给 crm-app（技术方案 1.3）。开发时转到本机 crm-app。
export default defineConfig({
  base: '/admin/',
  plugins: [react(), { name: 'app-name', transformIndexHtml: (html) => html.replace('%APP_NAME%', names.admin) }],
  server: { proxy: { '/api': 'http://127.0.0.1:8080' } },
  test: { environment: 'jsdom', globals: true, setupFiles: ['./src/setupTests.ts'] },
});
