import { test as base, expect, type Locator, type Page } from '@playwright/test';
import { appendFileSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';

// 所有 e2e 用例都从这里引 test / expect（不要直接引 @playwright/test）。
// 自动做的事（第 1 批，测试审查 🟡1）：每个用例前后各读一次模拟器的推断标记计数（GET /sim/inferred-hits，只增不减），
// 差值 > 0 就把"文件 TAB 标题路径"（和 JUnit 报告的 classname、name 一致，验收对照检查按它精确对）追加到 reports/inferred-hits-e2e.txt。
// 模拟器地址默认本机 8095（compose.build.yml 只在本机和 CI 映射这个端口）。
// CRM_E2E_INFERRED_REQUIRED=1（CI 设）：读不到计数就让用例失败，免得端口映射坏了、接口改名时核对静默失效（PR #6 测试 🟡3、运维安全 🟡6）；
// 不设（以后对着测试环境跑）时读不到就不记。
// 只能 1 个 worker：并行时差值会算到别的用例头上，命令行 --workers=4 覆盖了配置也拦（测试 🟡4）。
const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const REQUIRED = process.env.CRM_E2E_INFERRED_REQUIRED === '1';
export const INFERRED_HITS_FILE = process.env.CRM_E2E_INFERRED_FILE || 'reports/inferred-hits-e2e.txt';
// 期望结果不是"通过"的用例（test.fail、或直接改 testInfo.expectedStatus）记到这里，验收对照检查一律算没覆盖（PR #6 测试复审 🟡1）。
// 和 JUnit 报告放同一个目录（reports/），CI 一起上传。
export const EXPECTED_STATUS_FILE = 'reports/expected-status-e2e.txt';

async function hits(): Promise<number | null> {
  try {
    const res = await fetch(`${SIM}/sim/inferred-hits`, { signal: AbortSignal.timeout(2000) });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const n = Number((await res.json()).answer.count);
    if (!Number.isFinite(n)) throw new Error('回应里没有 count');
    return n;
  } catch (e) {
    if (REQUIRED) throw new Error(`读不到模拟器的推断标记计数（${SIM}/sim/inferred-hits）：${(e as Error).message}`);
    return null;
  }
}

export const test = base.extend<{ inferredHits: void }>({
  inferredHits: [
    async ({}, use, testInfo) => {
      if (testInfo.config.workers !== 1) throw new Error(`e2e 只能 1 个 worker（现在 ${testInfo.config.workers}）：推断标记按用例前后的差值记`);
      const key = `${testInfo.titlePath[0]}\t${testInfo.titlePath.slice(1).join(' › ')}\n`;
      const record = (file: string) => {
        mkdirSync(dirname(file), { recursive: true });
        appendFileSync(file, key);
      };
      const before = await hits();
      await use();
      if (testInfo.expectedStatus !== 'passed') record(EXPECTED_STATUS_FILE);
      const after = await hits();
      if (before !== null && after !== null && after > before) record(INFERRED_HITS_FILE);
    },
    { auto: true },
  ],
});

export { expect };
export type { Locator, Page, Request } from '@playwright/test';

/**
 * 页面上那个 antd **Modal**（对话框），等它的打开动画放完再交给用例点里面的按钮。
 * 只认 Modal 用的 `ant-zoom-*` 动画类：Drawer、Popover 之类用别的动画类，这里会直接放行（等不到它们的动画），别拿来等这些（PR #21 审查 🟢4）。
 * 为什么要等（2026-12-11 本机复现审批挂起用例时另外抓到的问题，**不是** CI 那次"期望 2 实际 1"的原因——那次是 getByText 子串匹配，PR #21 审查 🟢3）：antd 弹窗打开时先挂 `ant-zoom-appear-start`（动画暂停、元素按原尺寸静止不动），
 * 下一步才换成 `ant-zoom-appear-active`，从 scale(0.2) 以触发按钮的位置为原点放大。Playwright 的"可见、稳定"检查在这两步之间就能通过，
 * 算好坐标后动画开始，按钮被缩到别处，鼠标按下 / 抬起落空：点击"完成"了，onOk 却没调（本机限核下 20 次 1 次，撤回确认框）。
 * 动画放完 rc-motion 会去掉 `ant-zoom-*` 类，这里等的是这个状态，不是固定时长。只有一个弹窗时用；关弹窗后用 `expect(…).toBeHidden()`。
 */
export async function shownDialog(page: Page) {
  const d = page.getByRole('dialog');
  await expect(d).toBeVisible();
  await expect(d).not.toHaveClass(/\bant-zoom-(appear|enter)\b/);
  return d;
}

/**
 * 页面上正开着的那个 antd **Select 下拉**，等它的打开动画放完再交给用例点选项或量坐标（2026-12-22，#153 合并后 staging e2e 红：
 * list-range-all-layout L19 IB 列表 390 宽 en"时间下拉左边出界 -4"）。
 * 为什么要等：下拉打开时挂 `ant-slide-up-appear`（在上方弹出时是 `ant-slide-down-*`，再次打开是 `-enter`），约 0.2 秒里 scaleY 0.8 → 1，
 * 这段时间点选项 Playwright 判"不稳定"要重试；**重试时它换着用 4 种滚动对齐（不滚 / end / center / start）把元素滚进视口**，
 * 第 3 次重试用 inline: 'start'，页面能横滑时（IB 列表 390 宽表格把整页撑到 927）整页被横着滚 16 像素，之后量到的坐标全偏，
 * 偶发与否看重试了几次（本机 30 次 3 次）。动画放完 rc-motion 会去掉这些类，这里等的是这个状态，不是固定时长。
 * 只有一个下拉开着时用（`toHaveCount(1)` 也等前一个下拉的收起动画放完）；选项用 `dropdownOption(下拉, 文字)` 或 `下拉.getByTitle(…, { exact: true })`，
 * 点选项用下面的 `chooseOption(选项)`。
 * 机器检查：`scripts/check-e2e-text.mjs` 第三条规则——e2e 里字符串写 `ant-select-dropdown` / `ant-select-item` 一律报，只放行这里两个函数。
 */
export async function shownSelectDropdown(page: Page) {
  const d = page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)');
  await expect(d).toHaveCount(1);
  await expect(d).toBeVisible();
  await expect(d).not.toHaveClass(/\bant-slide-(up|down)-(appear|enter)\b/);
  return d;
}

/** `shownSelectDropdown` 拿到的下拉里的选项（hasText 语义同 Playwright：字符串是子串、不分大小写，要精确就传正则） */
export function dropdownOption(dropdown: Locator, hasText: string | RegExp) {
  return dropdown.locator('.ant-select-item-option', { hasText });
}

/**
 * 点 antd Select 下拉里的一个选项，并等 rc-select 把"焦点拉回选择框"那一步做完，再交给用例填下一个框（crm-e2e#1）。
 * 起因：portal-kyc-ui 第二步 step-agree 偶发找不到（#178、#356 两次），失败时"居住地址"是空的、别的字段都在。
 * rc-select 14.16.8 在下拉里按下鼠标时登记一个 0 毫秒定时器（BaseSelect onInternalMouseDown）：焦点不在下拉里就把焦点拉回选择框。
 * CI 上这个定时器可能排到 Playwright 下一步 fill 的"聚焦"和"输入"之间（浏览器输入任务优先于定时器），
 * 字就打进了选择框的搜索框，下一个框一聚焦搜索字被清掉，看起来就是"那个框没填上"。本机扣住这个定时器能 10/10 复现同样的页面。
 * 做法：点完后在页面里登记一个 0 毫秒定时器并等它执行——HTML 规范规定同一页面、延时相同的定时器按登记先后执行，
 * 它执行时 rc-select 那个一定已经执行过；等的是这个顺序，不是固定时长。
 * 机器检查：`scripts/check-e2e-text.mjs` 第四条规则——对 dropdownOption(…) / shownSelectDropdown(…) 拿到的选项直接 .click() 一律报。
 */
export async function chooseOption(option: Locator) {
  await option.click();
  await option.page().evaluate(() => new Promise<void>((resolve) => setTimeout(resolve)));
}

/**
 * 门户注册页：国家选好之后填邮箱、点"发送验证码"，确认码真的发出去了再往下走（crm-e2e-sendcode#1）。
 * 起因：#295 合并时 portal-accounts 的 AC-03-03 偶发红在 codeFor（假邮箱里等不到这封码），看不出是哪一步没生效；
 * 推断是点"发送验证码"时邮箱没填进去或点击没生效（选完国家、推荐人条还在渲染），没证实。所以：等邮箱框可用 → fill → 断言框里就是这个邮箱
 * → 点发送 → 断言"验证码正在发往 <邮箱>"出现，之后才能去假邮箱取码（scripts/check-e2e-sendcode.mjs 管：点了发送验证码之后取码之前要有这一步）。
 * 带推广链接进来的，调用方在选国家之前先等推荐人条稳定（含打码名）。
 */
export async function sendRegisterCode(page: Page, email: string) {
  const box = page.getByLabel('邮箱');
  await expect(box).toBeEnabled();
  await box.fill(email);
  await expect(box).toHaveValue(email);
  await page.getByRole('button', { name: '发送验证码' }).click();
  await expect(page.getByTestId('code-sent')).toContainText(`验证码正在发往 ${email}`);
}
