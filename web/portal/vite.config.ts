/// <reference types="vitest/config" />
import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';
import names from '../names.json';

// 外部门户。浏览器标签显示经纪商品牌（names.portalBrand），不显示内部叫法"外部门户"。部署在 / 下；/api 由 Nginx 转给 crm-app（技术方案 1.3）。开发时转到本机 crm-app。
export default defineConfig({
  base: '/',
  plugins: [react(), { name: 'app-name', transformIndexHtml: (html) => html.replace('%APP_NAME%', names.portalBrand) }],
  server: { proxy: { '/api': 'http://127.0.0.1:8080' } },
  // shell.css 要在测试里按原文读出来核对样式（和后台一样；#362 审查 🟢4 角标颜色），其余 CSS 照默认不处理
  test: { environment: 'jsdom', globals: true, setupFiles: ['./src/setupTests.ts'], css: { include: [/shell\.css/] } },
});
