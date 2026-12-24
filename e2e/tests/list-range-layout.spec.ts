import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 第 6 批 B6-9c / B6-9d / B6-9g（LB-2 / AC-35-06）L5 起各后台列表加了时间下拉后在真浏览器里的排版：1440 / 1280 / 390 宽 × 中英文。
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
  /** 默认筛选里就有一项（提醒的状态默认"待处理"，原来就算一项筛选，记待统一修复）：没数据时是"没有符合筛选的结果"那种空状态 */
  defaultFiltered?: boolean;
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
  {
    id: 'L9 MT5 提醒',
    path: '/mt5/alerts',
    endpoint: '/api/admin/mt/alerts',
    perms: ['MT-01', 'MT-03'],
    defaultFiltered: true,
    wrap: (rows) => ({ items: rows, total: rows.length, size: 10, next: null, stats: { high: 1, overdue: 1, ...R } }),
    others: { '/api/admin/mt/overview': { accounts: 3, groups: 2, symbols: 5, openHigh: 1, openMedium: 0, overdue: 1, lastSync: null } },
    row: { id: 1, level: 'HIGH', category: 'SYMBOL', titleZh: `${LONG} 合约大小变了`, titleEn: `${LONG} contract size changed`, bodyZh: '100000 → 10000', bodyEn: '100000 → 10000',
      status: 'OPEN', createdAt: '2026-12-08T09:56:00', ackAt: null, overdue: true },
  },
  {
    id: 'L10 MT5 变更记录',
    path: '/mt5/changes',
    endpoint: '/api/admin/mt/changes',
    perms: ['MT-01'],
    wrap: (rows) => ({ items: rows, total: rows.length, size: 20, next: null, stats: R }),
    others: { '/api/admin/mt/overview': { accounts: 3, groups: 2, symbols: 5, openHigh: 0, openMedium: 0, overdue: 0, lastSync: null } },
    row: { id: 1, kind: 'GROUP', login: 5100231, field: 'group', before: 'real\\std', after: `real\\${LONG}`, source: 'MT5', orderRef: `REF-${LONG}`, severity: 'MEDIUM', status: 'OPEN',
      at: '2026-12-08T09:56:00', by: LONG },
  },
  {
    // B6-9g L14：默认状态"生效中"不算筛选；stats 回 olderActive=0（不出"另有 N 条"）
    id: 'L14 风控限制',
    path: '/risk',
    endpoint: '/api/admin/risk/restrictions',
    perms: ['FK-01', 'FK-02'],
    wrap: (rows) => ({ items: rows, total: rows.length, size: 20, next: null, stats: { ...R, olderActive: 0 } }),
    row: { id: 1, customerId: 9, customerNo: 'C8M3QZ7KD2X1', customerName: LONG, type: 'WITHDRAWAL', status: 'ACTIVE', reason: `核查资金来源 ${LONG}`,
      addedByName: LONG, addedAt: '2026-12-08T09:56:00', releasedByName: null, releasedAt: null, releaseReason: null },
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
          // DataList 的列表窄屏时筛选收在"筛选"按钮后面：先展开再量
          await expect(page.getByTestId('range-hint')).toHaveCount(n);
          const toggle = page.getByTestId('filters-toggle');
          if (await toggle.isVisible()) await toggle.click();
          const spans = page.getByTestId('span');
          await expect(spans).toHaveCount(n);
          for (let i = 0; i < n; i++) await expect(spans.nth(i)).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
          await expect(page.getByTestId('range-hint')).toHaveCount(n);
          expect(urls[0] && new URL(urls[0]).searchParams.get('span'), label('首次请求带 span')).toBe('30d');
          const emptyBox = c.defaultFiltered ? 'empty-filtered' : 'empty-never';
          if (empty && !c.defaultFiltered) await inside(page, '[data-testid=empty-span]', width, label('空状态说明'), n);
          else if (empty) await inside(page, '[data-testid=empty-filtered]', width, label('空状态'), n);
          else await expect(page.getByText(/Konstantinopolskaya-Wahlberg Alexandrovna/).first()).toBeVisible();
          await inside(page, '[data-testid=span]', width, label('时间下拉'), n);
          await inside(page, '[data-testid=range-hint]', width, label('范围提示'), n);
          // 通用排版检查只查这次加的部分（筛选条、范围提示、空状态）：这些页面原来的表格 / 标签页排版问题（L5 佣金明细：390 宽标签页横滑、
          // 层 / 手数列窄于 56px）不是时间段带来的，记在 PR 的待统一修复清单里，不在这里顺手改
          if (empty) await expect(page.getByTestId(emptyBox)).toHaveCount(n);
          await expect(page.locator('.ant-space:has([data-testid=span]), .filters:has([data-testid=span])').first()).toBeVisible();
          const scopes = [page.locator('.ant-space:has([data-testid=span]), .filters:has([data-testid=span])').first(), ...(await page.getByTestId('range-hint').all()),
            ...(empty ? await page.getByTestId(emptyBox).all() : [])];
          for (const sc of scopes) await expectNoLayoutProblems(page, label('排版'), { scope: sc });
          await ctx.close();
        });
      }
    }
  }
}
