// 机器检查（C165 ③，同类第 2 次）：门户每个 <Form> / <form> 都要 noValidate。
// 浏览器自带的校验（type=email、日期框的 min / max、required）会在 onFinish 之前自己拦下提交、弹它自己的气泡，
// 页面写好的提示（"未满 18 岁""证件已过期"、按错误码的提示）就出不来：F1 注册页（type=email）、F2 认证页（日期框）各撞过一次。
const sources = import.meta.glob(['./**/*.tsx', '!./**/*.test.tsx'], { query: '?raw', import: 'default', eager: true }) as Record<string, string>;

/** 找出没写 noValidate 的表单开标签（跨行的开标签按 > 截） */
export function formsWithoutNoValidate(src: string): string[] {
  const out: string[] = [];
  for (const m of src.matchAll(/<(Form|form)(\s[^>]*)?>/g)) {
    if (!/\bnoValidate\b/.test(m[0])) out.push(m[0].replace(/\s+/g, ' ').slice(0, 80));
  }
  return out;
}

test('门户每个表单都关掉浏览器自带校验（noValidate）', () => {
  expect(Object.keys(sources).length).toBeGreaterThan(5);
  const bad = Object.entries(sources).flatMap(([f, s]) => formsWithoutNoValidate(s).map((x) => `${f}: ${x}`));
  expect(bad).toEqual([]);
});

test('绕过：漏写 noValidate、写成别的属性、跨行写都能查出来；Form.Item 不算表单', () => {
  expect(formsWithoutNoValidate('<Form layout="vertical" onFinish={f}>')).toHaveLength(1);
  expect(formsWithoutNoValidate('<form\n  onSubmit={f}\n>')).toHaveLength(1);
  expect(formsWithoutNoValidate('<Form data-novalidate onFinish={f}>')).toHaveLength(1);
  expect(formsWithoutNoValidate('<Form layout="vertical"\n  noValidate onFinish={f}>')).toHaveLength(0);
  expect(formsWithoutNoValidate('<Form.Item label="x">')).toHaveLength(0);
});
