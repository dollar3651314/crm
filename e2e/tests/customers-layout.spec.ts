import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 客户列表（L1）加了注册时间筛选（第 6 批 B6-9，LB-2 / AC-35-06）后在真浏览器里的排版：1440 / 1280 / 390 宽 × 中英文。
// 页面、样式、Nginx 都是真的；接口换成固定数据（长客户名、长标签、长销售名；真后端主路径在 customers.spec.ts）。
// 先等要量的元素本身到齐再量（#116）：时间下拉显示"近 30 天"、范围提示、行到齐；整页不横滑；筛选条每一项、统计卡都在屏幕内；通用排版检查。
// 另核对首次请求就带 span=30d（前端显式发的约定，后端不带时间参数不筛）。

const OP = { staffId: 7, name: '运营O1', superAdmin: false, testAdmin: false, dataScope: 'ALL', perms: ['KH-01', 'KH-11', 'XS-04'] };
const row = (i: number) => ({
  id: i, customerNo: `C8M3QZ7KD2X${i}`, email: `c***${i}@example.test`, name: i === 1 ? 'Konstantinopolskaya-Wahlberg Alexandrovna' : `客户${i}`,
  countryCode: 'TH', status: 'ACTIVE', salesId: 31, salesName: 'Bartholomew-Featherstonehaugh',
  // 第 2 行给长的上级 IB 名、其余没有上级（"没有上级（不返佣）"）：两种都曾在 1440 / 1280 中文被挤成竖条（#123 审查：假数据要能触发这个修复）
  parentIbName: i === 2 ? 'Featherstonehaugh-Cholmondeley Holdings' : null, parentIbNo: i === 2 ? 'IB7Q2M9K4D1X' : null,
  tags: ['重点客户', 'High-net-worth'], createdAt: '2026-12-08T09:00:00', refSource: '自然流量', kycVerifiedAt: '2026-12-08T10:00:00',
  lastLoginAt: null, lastFollowUp: null, lastFollowUpAt: null,
});
const LIST = { items: [row(1), row(2), row(3)], total: 3, size: 10, next: null, stats: { verified: 3, from: '2026-11-11', to: '2026-12-10' } };

async function open(page: Page, lang: 'zh-CN' | 'en', urls: string[]) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: OP }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  await page.route((u) => u.pathname === '/api/admin/customers/tags', (r) => r.fulfill({ json: { items: [{ id: 1, name: '重点客户' }], total: 1, size: 50, next: null } }));
  await page.route((u) => u.pathname === '/api/admin/customers/sales-options', (r) => r.fulfill({ json: { items: [{ id: 31, name: 'Bartholomew-Featherstonehaugh' }], dstFreeze: false } }));
  await page.route((u) => u.pathname === '/api/admin/customers', (r) => {
    urls.push(r.request().url());
    return r.fulfill({ json: LIST });
  });
  await page.goto('/admin/customers');
}

async function noPageScroll(page: Page, label: string) {
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
}

/** 桌面宽："上级 IB"列每一格只占一行（不被长客户名、长销售名挤成竖条；B6-9 排版 e2e 第一次跑抓到的问题） */
async function parentOneLine(page: Page, header: string, label: string) {
  const rows = page.locator('.ant-table-tbody tr.ant-table-row');
  await expect(rows).toHaveCount(3);
  await expect(page.locator('.ant-table-thead th').filter({ hasText: header })).toBeVisible();
  const col = (await page.locator('.ant-table-thead th').allTextContents()).findIndex((t) => t.trim() === header);
  expect(col, `${label}：找不到"${header}"列`).toBeGreaterThanOrEqual(0);
  const cells = await rows.evaluateAll((trs, c) => trs.map((tr) => {
    const td = tr.children[c] as HTMLElement;
    const cs = getComputedStyle(td);
    const line = parseFloat(cs.lineHeight) || parseFloat(cs.fontSize) * 1.5715;
    const range = document.createRange();
    range.selectNodeContents(td);
    return { text: td.textContent ?? '', h: range.getBoundingClientRect().height, line };
  }), col);
  for (const x of cells) expect(x.h, `${label}："${x.text}" 折成了 ${Math.round(x.h / x.line)} 行`).toBeLessThan(x.line * 1.5);
}

async function inside(page: Page, sel: string, width: number, label: string, min = 1) {
  const els = page.locator(sel);
  const n = await els.count();
  expect(n, `${label}：${sel} 应至少 ${min} 个，实际 ${n}`).toBeGreaterThanOrEqual(min);
  for (let i = 0; i < n; i++) {
    const b = (await els.nth(i).boundingBox())!;
    expect(b.x, `${label}：${sel} 第 ${i + 1} 个左边出界`).toBeGreaterThanOrEqual(0);
    expect(b.x + b.width, `${label}：${sel} 第 ${i + 1} 个右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
  }
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [1440, 1280, 390]) {
    test(`客户列表排版 ${width} 宽（${lang}）：注册时间筛选默认近 30 天、首次请求带 span=30d；筛选条、统计卡、行都在屏幕内，不横滑（B6-9 LB-2）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      const urls: string[] = [];
      await open(page, lang, urls);
      // 窄屏筛选条收起，点"筛选"才展开（DataList）
      if (width === 390) await page.getByTestId('filters-toggle').click();
      const span = page.getByTestId('span');
      await expect(span).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
      await expect(page.getByTestId('range-hint')).toBeVisible();
      await expect(page.getByText('Konstantinopolskaya-Wahlberg Alexandrovna', { exact: true }).first()).toBeVisible();
      await expect(page.getByText(/Featherstonehaugh-Cholmondeley Holdings/).first()).toBeVisible();
      expect(new URL(urls[0]).searchParams.get('span'), label('首次请求带 span')).toBe('30d');
      await noPageScroll(page, label('客户列表'));
      await inside(page, '[data-testid=span]', width, label('时间下拉'));
      await inside(page, '[data-testid=range-hint]', width, label('范围提示'));
      await inside(page, '[data-testid^=kpi-]', width, label('统计卡'), 2);
      if (width === 390) await inside(page, '.dl-card', width, label('客户卡片'), 3);
      else await parentOneLine(page, lang === 'en' ? 'Parent IB' : '上级 IB', label('上级 IB 列'));
      await expectNoLayoutProblems(page, label('客户列表'));
      await ctx.close();
    });
  }
}
