// 第 0 批骨架：只有一个占位页，证明构建、类型检查、单元测试和端到端冒烟都通。页面按开发计划从第 1 批起照原型 v6 做
// （antd 和 Trading 的页面外壳第 1 批才接）。名字只在 web/names.json 写一次。
import names from '../../names.json';

export function App() {
  return (
    <main>
      <h1>{names.portal}</h1>
      <p data-testid="skeleton">crm portal skeleton</p>
    </main>
  );
}
