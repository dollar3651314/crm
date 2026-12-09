// 第 0 批骨架：只有一个占位页，证明构建、类型检查、单元测试和端到端冒烟都通。页面按开发计划从第 1 批起照原型 v6 做。
export function App() {
  return (
    <main>
      <h1>内部后台</h1>
      <p data-testid="skeleton">crm admin skeleton</p>
    </main>
  );
}
