import { chooseOption, expect, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 第 6 批 B6-9g（LB-2 / AC-35-06）在真浏览器里量这次加的时间下拉：
// - 默认"全部"的目录类列表（L19 IB 列表、L21 方案的 IB 链、L17 IB 门户名下客户；LB-2 例外，同 L11 员工）：下拉显示"全部（不限时间）"、首次请求不带时间参数；
//   选"近 30 天"后请求带 span=30d、范围提示出来；
// - IB 门户佣金明细（L18）：下拉默认"近 30 天"、首次请求带 span=30d、范围提示在屏内。
// 1280 / 390 宽 × 中英文；页面、样式是真的，接口换成固定数据（长名字）。只量这次加的部分（筛选条、范围提示）。

const LONG = 'Konstantinopolskaya-Wahlberg Alexandrovna';
const R = { from: '2026-11-11', to: '2026-12-10' };

interface Case {
  id: string;
  portal: boolean;
  path: string;
  endpoint: string;
  /** 首次请求带的 span（默认全部 = 不带） */
  first: string | null;
  body: (timed: boolean) => object;
  others: Record<string, object>;
  perms?: string[];
}

const CASES: Case[] = [
  {
    id: 'L19 IB 列表',
    portal: false,
    path: '/ibtree',
    endpoint: '/api/admin/ib/list',
    first: null,
    perms: ['IB-01'],
    others: {},
    body: (timed) => ({ items: [{ ibNo: 'C8M3QZ7KD2X1', name: LONG, level: 2, status: 'ACTIVE', promoCode: 'IB1234ABCD', parentNo: 'C8M3QZ7KD2X2', parentName: LONG,
      plan: LONG, customers: 3, subIbs: 1, sales: LONG }], total: 1, size: 20, next: null, stats: { plans: [], ...(timed ? R : {}) } }),
  },
  {
    id: 'L21 方案的 IB 链',
    portal: false,
    path: '/plans/5/chains',
    endpoint: '/api/admin/rebate/plans/5/chains',
    first: null,
    perms: ['FY-01'],
    others: {
      '/api/admin/rebate/plans/5': { id: 5, name: LONG, status: 'ACTIVE', open: null, chainCount: 1,
        active: { id: 8, no: 1, status: 'ACTIVE', approvalNo: 'APR-20261209-0001', effectiveFrom: '2026-12-09 10:00:00', cells: [] } },
      '/api/admin/rebate/options': { groups: [], symbolGroups: [], symbols: [], tops: [] },
    },
    body: (timed) => ({ items: [{ bottomIbId: 12, members: [{ id: 11, name: LONG }, { id: 12, name: LONG }], cells: [], status: 'ACTIVE', pendingNo: null, no: 1, from: '2026-12-09 10:00:00' }],
      total: 1, size: 20, next: null, stats: { chains: 1, active: 1, pending: 0, over: 0, ...(timed ? R : {}) } }),
  },
  {
    id: 'L17 名下客户（门户）',
    portal: true,
    path: '/ib/clients',
    endpoint: '/api/portal/ib/customers',
    first: null,
    others: {},
    body: (timed) => ({ items: [{ account: 5100500, client: 'K**', email: 'k***@example.com', kyc: 'VERIFIED', typeZh: LONG, typeEn: LONG, source: 'SUB', via: 'K**',
      openedAt: '2026-12-01 10:00:00' }], stats: { accounts: 1, direct: 0, viaSub: 1, ...(timed ? R : {}) } }),
  },
  {
    id: 'L18 佣金明细（门户）',
    portal: true,
    path: '/commission',
    endpoint: '/api/portal/ib/commissions',
    first: '30d',
    others: {
      '/api/portal/ib/commission-summary': { pending: '1234567.89', balance: '0.00', frozen: '0.00', debt: '0.00', available: '0.00', commissionFrozen: false, frozenSettlements: '0.00' },
      '/api/portal/ib/withdrawals': { items: [] },
    },
    body: () => ({ items: [{ timeUtc: '2026-12-08T09:56:00', serverDay: '2026-12-08', settleDay: '2026-12-08', deal: '7001', login: '880001', symbol: 'EURUSD', lots: '1.00',
      rate: '6.00', amount: '1234567.89', status: 'PENDING' }], total: 1, size: 20, next: null, stats: R }),
  },
];

async function open(page: Page, c: Case, lang: 'zh-CN' | 'en', urls: string[]) {
  if (c.portal) {
    await page.addInitScript((l) => localStorage.setItem('crm-portal-lang', l), lang);
    await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: { customerNo: 'C8M3QZ7KD2X6', email: 'demo@example.invalid', country: 'SG', status: 'ACTIVE',
      kycLocked: false, mainBalance: '0.00', name: LONG, referrer: null, accountManager: null, lang: lang === 'en' ? 'en' : 'zh', isIb: true } }));
    await page.route('**/api/ping', (r) => r.fulfill({ json: { serverDay: '2026-12-10', serverOffsetHours: 2 } }));
    await page.route('**/api/portal/notices/unread', (r) => r.fulfill({ json: { unread: 0 } })); // #222 起门户外壳每页都问未读消息数（红点）
  } else {
    await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
    await page.route('**/api/admin/me', (r) => r.fulfill({ json: { staffId: 7, name: '运营', superAdmin: false, testAdmin: false, dataScope: 'ALL', perms: c.perms } }));
    await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
    await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
    await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
    await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0, count: 0 } }));
  }
  for (const [p, body] of Object.entries(c.others)) await page.route((u) => u.pathname === p, (r) => r.fulfill({ json: body }));
  await page.route((u) => u.pathname === c.endpoint, (r) => {
    urls.push(r.request().url());
    const timed = new URL(r.request().url()).searchParams.has('span');
    return r.fulfill({ json: c.body(timed) });
  });
  await page.goto(c.portal ? c.path : `/admin${c.path}`);
}

async function inside(page: Page, sel: string, width: number, label: string) {
  const b = (await page.locator(sel).first().boundingBox())!;
  expect(b.x, `${label}：${sel} 左边出界`).toBeGreaterThanOrEqual(0);
  expect(b.x + b.width, `${label}：${sel} 右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
}

for (const c of CASES) {
  for (const lang of ['zh-CN', 'en'] as const) {
    for (const width of [1280, 390]) {
      test(`${c.id} ${width} 宽（${lang}）：时间下拉${c.first ? '默认近 30 天、首次请求带 span=30d' : '默认全部、首次请求不带时间参数，选近 30 天带 span=30d'}；下拉、范围提示在屏内、不横滑（B6-9g）`, async ({ browser }) => {
        const ctx = await browser.newContext({ viewport: { width, height: 900 } });
        const page = await ctx.newPage();
        const label = (p: string) => `${c.id} / ${lang} / ${width} / ${p}`;
        const urls: string[] = [];
        await open(page, c, lang, urls);
        // 有一行了 = 加载完（表格行；方案的 IB 链是一条链一个框）
        await expect(page.locator('.ant-table-row, .chain-box').first()).toBeVisible();
        const span = page.getByTestId('span');
        await expect(span).toHaveCount(1);
        expect(urls[0] && new URL(urls[0]).searchParams.get('span'), label('首次请求的 span')).toBe(c.first);
        if (c.first) {
          await expect(span).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
        } else {
          await expect(span).toContainText(lang === 'en' ? 'All (any time)' : '全部（不限时间）');
          await expect(page.getByTestId('range-hint')).toHaveCount(0);
          await span.click();
          await chooseOption((await shownSelectDropdown(page)).getByTitle(lang === 'en' ? 'Last 30 days' : '近 30 天', { exact: true }));
          await expect.poll(() => urls.length).toBeGreaterThan(1);
          expect(new URL(urls[urls.length - 1]).searchParams.get('span'), label('选近 30 天后')).toBe('30d');
        }
        await expect(page.getByTestId('range-hint')).toBeVisible();
        await inside(page, '[data-testid=span]', width, label('时间下拉'));
        await inside(page, '[data-testid=range-hint]', width, label('范围提示'));
        const bar = page.locator('.ant-space:has([data-testid=span])').first();
        await expectNoLayoutProblems(page, label('排版'), { scope: bar });
        await expectNoLayoutProblems(page, label('排版'), { scope: page.getByTestId('range-hint') });
        await ctx.close();
      });
    }
  }
}
