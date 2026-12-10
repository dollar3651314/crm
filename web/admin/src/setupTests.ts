import '@testing-library/jest-dom/vitest';

// jsdom 没有 matchMedia：Ant Design 的表格、描述列表按屏幕宽度排版要用它。这里一律回"不匹配"（按宽屏排版）
if (!window.matchMedia) {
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
