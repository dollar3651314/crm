import '@testing-library/jest-dom/vitest';

// jsdom 没有 matchMedia：Ant Design 的描述列表、步骤条按屏幕宽度排版要用它。这里一律回"不匹配"（按宽屏排版）（照后台 setupTests）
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
