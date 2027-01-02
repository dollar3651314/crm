import { chooseOption, dropdownOption, expect, shownSelectDropdown, test } from '../support/fixtures';

// crm-e2e#1：chooseOption 自己的回归用例——点完下拉选项紧接着填下一个框，字不能丢。
// 起因：portal-kyc-ui 第二步 step-agree 偶发找不到（#178、#356），失败时"居住地址"是空的、别的字段都在。
// rc-select 在下拉里按下鼠标时登记一个 0 毫秒定时器，执行时焦点不在下拉里就把焦点拉回选择框；
// CI 上它偶尔排到 fill 的"聚焦"和"输入"之间，字就进了选择框的搜索框。本机 CPU 限速 20 倍跑 90 次也撞不上，
// 所以这里把那一刻做成确定的：页面脚本扣住"按下鼠标时登记的 0 毫秒定时器"，等焦点进了选择框以外的框才放行
// （一旦开始扣，后登记的 0 毫秒定时器也排在它后面，符合 HTML 规范"同延时按登记先后"；兜底 2 秒放行——比"点完等一会儿"这类固定等待长，换成固定等待修不绿这条）。
// 去掉 chooseOption 里等定时器那一步，这条用例稳定红（邮箱框是空的，字进了"居住国家"的搜索框）。
// 边界（#359 审查 crm-review#97 🟢1）：2 秒兜底放行分不出"按顺序等到 rc-select 的定时器"和"干等很久"——
//   chooseOption 要是改成固定等 2 秒以上，这条也会绿（等 500 毫秒会红）。"不许用固定等待"靠审查和 chooseOption 的写法守，这条用例管不到。

test('选完下拉选项马上填下一个框：rc-select 拉回焦点晚到也不吞字', async ({ page }) => {
  await page.addInitScript(() => {
    const orig = window.setTimeout.bind(window);
    const held: Array<() => void> = [];
    let inMouseDown = false;
    let fallback: ReturnType<typeof setTimeout> | undefined;
    const release = () => {
      if (fallback !== undefined) clearTimeout(fallback);
      fallback = undefined;
      held.splice(0).forEach((f) => f());
    };
    // 捕获阶段记下"正在处理按下鼠标"，冒泡到 window 时（React 的处理都跑完了）清掉。这条用例里只有点选择框、点选项两次按下，
    // 点选择框时 rc-select 不登记定时器（按下的不在下拉里），所以扣住的就是点选项时那一个
    window.addEventListener('mousedown', () => {
      inMouseDown = true;
    }, true);
    window.addEventListener('mousedown', () => {
      inMouseDown = false;
    });
    // 焦点进了选择框以外的框（fill 先聚焦再输入）：在输入之前放行
    document.addEventListener('focusin', (e) => {
      if (held.length && (e.target as Element | null)?.getAttribute?.('role') !== 'combobox') queueMicrotask(release);
    }, true);
    (window as unknown as { setTimeout: unknown }).setTimeout = (cb: unknown, ms?: number, ...args: unknown[]) => {
      if (ms || typeof cb !== 'function' || !(inMouseDown || held.length)) return orig(cb as TimerHandler, ms, ...args);
      held.push(() => (cb as (...a: unknown[]) => void)(...args));
      if (fallback === undefined) fallback = orig(release, 2000);
      return -1;
    };
  });
  await page.goto('/register');
  const country = page.getByRole('combobox', { name: '居住国家' });
  await country.click();
  await country.fill('泰国');
  await chooseOption(dropdownOption(await shownSelectDropdown(page), '泰国').first());
  const email = 'refocus-check@example.invalid';
  await page.getByLabel('邮箱').fill(email);
  await expect(page.getByLabel('邮箱')).toHaveValue(email);
  await expect(page.getByRole('combobox', { name: '居住国家' })).toHaveValue('');
  await expect(page.getByTestId('country')).toContainText('泰国 (TH)');
});
