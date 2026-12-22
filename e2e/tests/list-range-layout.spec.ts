import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 第 6 批 B6-9c / B6-9d（LB-2 / AC-35-06）L5 起各后台列表加了时间下拉后在真浏览器里的排版：1440 / 1280 / 390 宽 × 中英文。
// 页面、样式都是真的；接口换成固定数据（长名字）。每个列表量：时间下拉显示"近 30 天"、首次请求带 span=30d、范围提示在屏内；
// 有数据 / 没数据（空状态说明只显示所选时间段）两种，这次加的筛选条、范围提示、空状态在屏内、过通用排版检查。加一个列表就往 CASES 里加一条。

const STAFF = { staffId: 7, name: '运营', superAdmin: false, testAdmin: false, dataScope: 'ALL' };
const R = { from: '2026-11-11', to: '2026-12-10' };
const LONG = 'Konstantinopolskaya-Wahlberg Alexandrovna';

interface Case {
  id: string;
  path: string;
  /** 被量的列表接口（pathname） */
  endpoint: string;
  /** 有数据时的一行 */
  row: object;
  /** 列表回的形状：分页（items / total / stats）是默认 */
  wrap?: (rows: object[]) => object;
  /** 页面上别的接口（pathname → 回什么） */
  others?: Record<string, object>;
  /** 看这一页要的权限 */
  perms: string[];
  /** 页面上有几个时间下拉（同一页几张表） */
  spans?: number;
}

const paged = (rows: object[]) => ({ items: rows, total: rows.length, size: 20, next: null, stats: { items: rows.length, deals: rows.length, amount: '1234567.89', ...R } });

const CASES: Case[] = [
  {
    id: 'L5 佣金明细',
    path: '/commission',
    endpoint: '/api/admin/commission/items',
    perms: ['FY-05'],
    row: { deal: 5001, login: 880001, timeUtc: '2026-12-08T09:56:00', serverDay: '2026-12-08', ibId: 3, ibNo: 'C8M3QZ7KD2X1', ibName: LONG, layer: 1,
      group: 'real\\std', symbolGroup: 'Forex\\Major', symbol: 'EURUSD', lots: '1', rate: '6.00', amount: '1234567.89', reason: null, status: 'PENDING' },
  },
  {
    id: 'L6 日结单',
    path: '/commission?tab=settlements',
    endpoint: '/api/admin/commission/settlements',
    perms: ['FY-05'],
    wrap: (rows) => ({ items: rows, total: rows.length, size: 20, next: null, stats: { settlements: rows.length, amount: '1234567.89', frozen: 0, ...R } }),
    row: { id: 1, serverDay: '2026-12-08', ibId: 3, ibNo: 'C8M3QZ7KD2X1', ibName: LONG, status: 'FROZEN', items: 12, deals: 12, lots: '123.45',
      amount: '1234567.89', lateDeals: 3, repaid: '1234.56', fundTxNo: 'COM-261208-000001', settledAtUtc: '2026-12-09T00:20:00' },
  },
  {
    id: 'L7 提佣单',
    path: '/commission?tab=withdrawals',
    endpoint: '/api/admin/commission/withdrawals',
    perms: ['FY-05', 'SP-07'],
    wrap: (rows) => ({ items: rows, total: rows.length, size: 20, next: null, stats: R }),
    row: { id: 1, txNo: 'CWD-261208-000001', ibNo: 'C8M3QZ7KD2X1', ibName: LONG, status: 'WITHDRAWN', amount: '1234567.89',
      createdAt: '2026-12-08T09:56:00.123', updatedAt: '2026-12-08T09:56:00' },
  },
  {
    id: 'L8 IB 申请',
    path: '/ibapps',
    endpoint: '/api/admin/ib/applications',
    perms: ['SP-08'],
    wrap: (rows) => ({ items: rows, total: rows.length, size: 20, next: null, stats: R }),
    others: { '/api/admin/approvals/badge': { count: 0 } },
    row: { no: 'SP-261208-000001', status: 'PENDING', approvalStatus: 'CLAIMED', approvalId: 78, claimedByName: LONG, source: 'ADMIN', customerNo: 'C8M3QZ7KD2X1',
      customerName: LONG, initiator: LONG, parentNo: 'C8M3QZ7KD2X2', parentName: LONG, inviterNo: null, createdAt: '2026-12-08 09:56:00' },
  },
];

async function open(page: Page, c: Case, lang: 'zh-CN' | 'en', empty: boolean, urls: string[]) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: { ...STAFF, perms: c.perms } }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  for (const [p, body] of Object.entries(c.others ?? {})) await page.route((u) => u.pathname === p, (r) => r.fulfill({ json: body }));
  await page.route((u) => u.pathname === c.endpoint, (r) => {
    urls.push(r.request().url());
    const rows = empty ? [] : [c.row];
    return r.fulfill({ json: (c.wrap ?? paged)(rows) });
  });
  await page.goto(`/admin${c.path}`);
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

for (const c of CASES) {
  for (const lang of ['zh-CN', 'en'] as const) {
    for (const width of [1440, 1280, 390]) {
      for (const empty of [false, true]) {
        test(`${c.id} ${width} 宽（${lang}，${empty ? '没数据' : '有数据'}）：时间下拉默认近 30 天、首次请求带 span=30d、范围提示${empty ? '、空状态说明' : ''}在屏内，新加部分不横滑（B6-9c）`, async ({ browser }) => {
          const ctx = await browser.newContext({ viewport: { width, height: 900 } });
          const page = await ctx.newPage();
          const label = (p: string) => `${c.id} / ${lang} / ${width} / ${empty ? '空' : '有'} / ${p}`;
          const urls: string[] = [];
          await open(page, c, lang, empty, urls);
          const n = c.spans ?? 1;
          const spans = page.getByTestId('span');
          await expect(spans).toHaveCount(n);
          for (let i = 0; i < n; i++) await expect(spans.nth(i)).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
          await expect(page.getByTestId('range-hint')).toHaveCount(n);
          expect(urls[0] && new URL(urls[0]).searchParams.get('span'), label('首次请求带 span')).toBe('30d');
          if (empty) await inside(page, '[data-testid=empty-span]', width, label('空状态说明'), n);
          else await expect(page.getByText(/Konstantinopolskaya-Wahlberg Alexandrovna/).first()).toBeVisible();
          await inside(page, '[data-testid=span]', width, label('时间下拉'), n);
          await inside(page, '[data-testid=range-hint]', width, label('范围提示'), n);
          // 通用排版检查只查这次加的部分（筛选条、范围提示、空状态）：这些页面原来的表格 / 标签页排版问题（L5 佣金明细：390 宽标签页横滑、
          // 层 / 手数列窄于 56px）不是时间段带来的，记在 PR 的待统一修复清单里，不在这里顺手改
          if (empty) await expect(page.getByTestId('empty-never')).toHaveCount(n);
          const scopes = [page.locator('.ant-space:has([data-testid=span])').first(), ...(await page.getByTestId('range-hint').all()),
            ...(empty ? await page.getByTestId('empty-never').all() : [])];
          for (const sc of scopes) await expectNoLayoutProblems(page, label('排版'), { scope: sc });
          await ctx.close();
        });
      }
    }
  }
}
