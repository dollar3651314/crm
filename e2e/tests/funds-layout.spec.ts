import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 资金管理页（L2 资金流水：划转、出金、调账、入金回调待财务四张表）加了时间筛选（第 6 批 B6-9，LB-2 / AC-35-06）后在真浏览器里的排版：
// 1440 / 1280 / 390 宽 × 中英文。页面、样式都是真的；接口换成固定数据（长客户名）。
// 先等要量的元素到齐再量（#116）：四个时间下拉都显示"近 30 天"、四条范围提示；整页不横滑；下拉、范围提示在屏幕内；通用排版检查。
// 另核对四张表的首次请求都带 span=30d（前端显式发的约定，后端不带时间参数不筛）。

const FIN = { staffId: 7, name: '财务F1', superAdmin: false, testAdmin: false, dataScope: 'ALL', perms: ['ZJ-01', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
const R = { from: '2026-11-11', to: '2026-12-10' };
const NAME = 'Konstantinopolskaya-Wahlberg Alexandrovna';
const tx = { id: 1, txNo: 'TRF-261208-000001', type: 'WALLET_TO_MT5', status: 'MANUAL', customerNo: 'C8M3QZ7KD2X1', customerName: NAME, amount: '1234567.89',
  login: 5100231, createdAt: '2026-12-08T09:00:00' };
const wd = { id: 2, txNo: 'WDR-261208-000002', customerNo: 'C8M3QZ7KD2X1', customerName: NAME, status: 'PENDING', amount: '1234567.89', chain: 'TRC20',
  address: 'TQn9Y2khEsLJW1ChVWFMSMeRDow5KcbLSE', payoutNo: null, txHash: null, createdAt: '2026-12-08T09:00:00' };
const adj = { id: 3, txNo: 'ADJ-261208-000003', customerNo: 'C8M3QZ7KD2X1', customerName: NAME, status: 'PENDING', amount: '1234567.89', direction: 'ADD',
  source: 'NORMAL', walletKind: 'MAIN', createdAt: '2026-12-08T09:00:00' };
const dep = { id: 4, eventId: 'evt-b69-000000000000004', customerNo: 'C8M3QZ7KD2X1', customerName: NAME, paidAmount: '1234567.89', creditedAmount: '1234000.00',
  diffAmount: '567.89', financeStatus: 'PENDING', message: 'amount mismatch', receivedAt: '2026-12-08T09:00:00' };
const page1 = (items: object[]) => ({ items, total: items.length, size: 20, next: null, stats: R });

async function open(page: Page, lang: 'zh-CN' | 'en', urls: string[], empty = false) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: FIN }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  const lists: Record<string, object> = {
    '/api/admin/funds/transfers': page1([tx]),
    '/api/admin/funds/withdrawals': page1([wd]),
    '/api/admin/funds/adjustments': page1([adj]),
    '/api/admin/funds/deposit-exceptions': page1([dep]),
  };
  await page.route((u) => u.pathname in lists, (r) => {
    urls.push(r.request().url());
    return r.fulfill({ json: empty ? page1([]) : lists[new URL(r.request().url()).pathname] });
  });
  await page.goto('/admin/funds');
}

async function noPageScroll(page: Page, label: string) {
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
}

async function inside(page: Page, sel: string, width: number, label: string, n: number) {
  const els = page.locator(sel);
  await expect(els).toHaveCount(n);
  for (let i = 0; i < n; i++) {
    const b = (await els.nth(i).boundingBox())!;
    expect(b.x, `${label}：${sel} 第 ${i + 1} 个左边出界`).toBeGreaterThanOrEqual(0);
    expect(b.x + b.width, `${label}：${sel} 第 ${i + 1} 个右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
  }
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [1440, 1280, 390]) {
    test(`资金管理四张表排版 ${width} 宽（${lang}）：时间筛选默认近 30 天、首次请求都带 span=30d；下拉、范围提示在屏幕内，不横滑（B6-9 LB-2）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      const urls: string[] = [];
      await open(page, lang, urls);
      const spans = page.getByTestId('span');
      await expect(spans).toHaveCount(4);
      for (let i = 0; i < 4; i++) await expect(spans.nth(i)).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
      await expect(page.getByTestId('range-hint')).toHaveCount(4);
      await expect(page.getByText(/Konstantinopolskaya-Wahlberg Alexandrovna/)).toHaveCount(4);
      for (const p of ['transfers', 'withdrawals', 'adjustments', 'deposit-exceptions']) {
        const first = urls.find((u) => new URL(u).pathname === `/api/admin/funds/${p}`);
        expect(first && new URL(first).searchParams.get('span'), label(`${p} 首次请求带 span`)).toBe('30d');
      }
      await noPageScroll(page, label('资金管理'));
      await inside(page, '[data-testid=span]', width, label('时间下拉'), 4);
      await inside(page, '[data-testid=range-hint]', width, label('范围提示'), 4);
      await expectNoLayoutProblems(page, label('资金管理'));
      await ctx.close();
    });
  }
}

// B6-9b 复审 🟡：四张表都没有数据时的空状态（说明只显示所选时间段）在屏幕内、不横滑
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [1280, 390]) {
    test(`资金管理四张表空状态 ${width} 宽（${lang}）：每张表写"只显示所选时间段"，在屏幕内、不横滑（B6-9b）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / 空状态 ${p}`;
      await open(page, lang, [], true);
      await expect(page.getByTestId('range-hint')).toHaveCount(4);
      await inside(page, '[data-testid=empty-span]', width, label('说明'), 4);
      await noPageScroll(page, label('资金管理'));
      await expectNoLayoutProblems(page, label('资金管理'));
      await ctx.close();
    });
  }
}
