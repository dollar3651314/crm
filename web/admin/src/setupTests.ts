import '@testing-library/jest-dom/vitest';

// jsdom 没有 matchMedia：Ant Design 的表格、描述列表按屏幕宽度排版要用它。这里一律回"不匹配"（按宽屏排版）
// 用 node 环境跑的测试（examplesBuild.test.ts 真的跑 vite 构建）没有 window，跳过
if (typeof window !== 'undefined' && !window.matchMedia) {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: (query: string) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: () => {},
      removeListener: () => {},
      addEventListener: () => {},
      removeEventListener: () => {},
      dispatchEvent: () => false,
    }),
  });
}
