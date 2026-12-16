import '@testing-library/jest-dom/vitest';
import { unboundNwsapiCaches } from './testsupport/nwsapiCache';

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

// jsdom 的选择器缓存上限 1000 条，antd 样式规则一多就每次重新编译，*ByRole 查询很慢（PR #27 第 4 轮，见 testsupport/nwsapiCache.ts）
if (typeof document !== 'undefined') {
  const replaced = unboundNwsapiCaches(document);
  if (replaced !== 8) throw new Error(`nwsapi 缓存只换掉了 ${replaced} 个（应为 8 个）：jsdom / nwsapi 的内部结构变了，检查 testsupport/nwsapiCache.ts`);
}
