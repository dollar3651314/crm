import { expect, test, type Page } from '../support/fixtures';

// 页头、二级菜单滚动时贴在顶栏下方（crm-sticky-tabs#1，Amos 2026-12-30："向上滑动页面时，要把这个二级菜单固定到顶部……如果没有二级菜单，也要有一个固定位置"）。
// 真页面、真样式；接口换成固定数据（长列表，页面能滚很远）。1440 宽和手机 390 宽各跑一次：
//   ① 后台「佣金与日结」（有二级菜单）：滚到底，二级菜单贴在顶栏正下方、在可视区里、没被别的东西盖住，点"日结单"切过去；
//      切完二级菜单还贴着顶（换内容不把它甩出屏幕），手机上二级菜单不换行（一行、横向放不下就横滑）、高度不超过屏幕的 1/8；
//   ② 后台「客户列表」（没有二级菜单）：滚到底，页头（h1）贴在顶栏正下方、看得见；
//   ③ 门户「名下客户」（IB 端，没有二级菜单）：滚到底，页头贴在门户顶栏正下方、看得见。
// 变异（去掉 .page-head / .sub-nav 的 position:sticky）三条都红：见 PR 描述。

const LONG = 'Konstantinopolskaya-Wahlberg Alexandrovna';
const R = { from: '2026-11-11', to: '2026-12-10' };
const N = 40;

const commRow = (i: number) => ({ deal: 7000 + i, login: 880001, timeUtc: '2026-12-08T09:56:00', serverDay: '2026-12-08', ibId: 1, ibNo: 'IB7Q2M9K4D1X', ibName: LONG,
  layer: 1, group: 'real\\std', symbolGroup: 'FX', symbol: 'EURUSD', lots: '1.00', rate: '6.00', amount: '1234.56', reason: null, status: 'PENDING' });
const custRow = (i: number) => ({ id: i, customerNo: `C8M3QZ7KD${String(i).padStart(3, '0')}`, email: `c***${i}@example.test`, name: `客户${i}`, countryCode: 'TH',
  status: 'ACTIVE', salesId: 31, salesName: 'Bartholomew', parentIbName: null, parentIbNo: null, tags: [], createdAt: '2026-12-08T09:00:00', refSource: '自然流量',
  kycVerifiedAt: '2026-12-08T10:00:00', lastLoginAt: null, lastFollowUp: null, lastFollowUpAt: null });
const ibCust = (i: number) => ({ account: 5100500 + i, client: 'K**', email: `k***${i}@example.com`, kyc: 'VERIFIED', typeZh: '标准账户', typeEn: 'Standard', source: 'DIRECT',
  via: null, openedAt: '2026-12-01 10:00:00' });
const settleRow = (i: number) => ({ id: i, serverDay: '2026-12-08', ibId: 1, ibNo: `IB7Q2M9K${String(i).padStart(4, '0')}`, ibName: LONG, status: 'SETTLED', items: 3,
  deals: 3, lots: '3.00', amount: '18.00', lateDeals: 0, repaid: '0.00', fundTxNo: null, settledAtUtc: '2026-12-08T22:00:00' });
const range = (n: number) => Array.from({ length: n }, (_, i) => i + 1);

async function admin(page: Page, perms: string[], lists: Record<string, object>, path: string) {
  await page.addInitScript(() => localStorage.setItem('crm-admin-lang', 'zh-CN'));
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: { staffId: 7, name: '运营', superAdmin: false, testAdmin: false, dataScope: 'ALL', perms } }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 外壳人人都问恢复状态（红条）
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0, count: 0 } }));
  for (const [p, body] of Object.entries(lists)) await page.route((u) => u.pathname === p, (r) => r.fulfill({ json: body }));
  await page.goto(`/admin${path}`);
}

/** 滚到底（等页面真的长到能滚，再滚，再等滚动停下） */
async function toBottom(page: Page, label: string) {
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollHeight - window.innerHeight), { message: `${label}：页面不够长，滚不动` }).toBeGreaterThan(600);
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  await expect.poll(() => page.evaluate(() => Math.round(window.scrollY + window.innerHeight - document.documentElement.scrollHeight))).toBeGreaterThanOrEqual(-1);
}

/** el 的上沿贴在顶栏下沿（±1px）、整块在可视区里、中心点上最上层的元素是它自己（没被顶栏或内容盖住） */
async function pinnedBelow(page: Page, sel: string, top: string, label: string) {
  const el = page.locator(sel).first();
  await expect(el).toBeVisible();
  const [b, t, vh] = await Promise.all([el.boundingBox(), page.locator(top).boundingBox(), page.evaluate(() => window.innerHeight)]);
  expect(b && t, `${label}：量不到 ${sel} 或顶栏`).toBeTruthy();
  expect(Math.abs(b!.y - (t!.y + t!.height)), `${label}：${sel} 上沿 ${Math.round(b!.y)}，顶栏下沿 ${Math.round(t!.y + t!.height)}（应该贴住）`).toBeLessThanOrEqual(1);
  expect(b!.y + b!.height, `${label}：${sel} 下沿出了屏幕`).toBeLessThanOrEqual(vh);
  const top1 = await el.evaluate((n) => {
    const r = n.getBoundingClientRect();
    const hit = document.elementFromPoint(r.left + Math.min(r.width / 2, 40), r.top + r.height / 2);
    return !!hit && n.contains(hit);
  });
  expect(top1, `${label}：${sel} 被别的元素盖住了`).toBe(true);
  return b!;
}

for (const width of [1440, 390]) {
  test(`有二级菜单的页（后台佣金与日结）${width} 宽：滚到底二级菜单贴在顶栏下方、点得动，切换后仍贴顶；不换行（crm-sticky-tabs#1）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 800 } });
    const page = await ctx.newPage();
    await admin(page, ['FY-05'], {
      '/api/admin/commission/items': { items: range(N).map(commRow), total: N, size: 20, next: null, stats: { items: N, deals: N, amount: '49382.40', ...R } },
      '/api/admin/commission/settlements': { items: range(N).map(settleRow), total: N, size: 20, next: null, stats: { settlements: N, amount: '720.00', frozen: 0, ...R } },
    }, '/commission');
    const label = `佣金与日结 ${width}`;
    await expect(page.getByText(/IB7Q2M9K4D1X/).first()).toBeVisible();
    const nav = page.getByTestId('sub-nav');
    await expect(nav.getByText('日结单', { exact: true })).toBeVisible();
    await toBottom(page, label);
    const b = await pinnedBelow(page, '[data-testid="sub-nav"]', '.topbar', label);
    if (width < 500) {
      // 手机：一行（高度不到屏幕的 1/8），五个选项都在同一行（横向放不下就横滑，不换行）；crm-proto-gap-2 H10 加了"未配返佣"，4 → 5
      expect(b.height, `${label}：二级菜单高 ${Math.round(b.height)}，占屏太多`).toBeLessThanOrEqual(800 / 8);
      await expect(nav.locator('.ant-segmented-item')).toHaveCount(5);
      const ys = await nav.locator('.ant-segmented-item').evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
      expect(new Set(ys).size, `${label}：二级菜单换行了（${ys.join(',')}）`).toBe(1);
    }
    await nav.getByText('日结单', { exact: true }).click();
    await expect(page).toHaveURL(/tab=settlements/);
    await expect(page.locator('.ant-segmented-item-selected')).toHaveText('日结单');
    // 切换后（日结单也是长列表）：页面停在"二级菜单刚好贴顶"的位置——二级菜单贴着顶栏，新内容从它下面的第一行开始（二级菜单原来位置上方的锚点也正好在顶栏下沿）。
    // 新内容太短、页面滚不了那么远时浏览器会停在最底，二级菜单照样整个在屏幕上（KeepNavAtTop 只滚到能滚到的位置）。
    await expect(page.getByText(/IB7Q2M9K0001/).first()).toBeAttached();
    await expect.poll(async () => page.evaluate(() => {
      const n = document.querySelector('[data-testid="sub-nav"]')!.getBoundingClientRect();
      const a = document.querySelector('.sub-nav-anchor')!.getBoundingClientRect();
      const t = document.querySelector('.topbar')!.getBoundingClientRect();
      return `二级菜单上沿离顶栏 ${Math.round(n.top - t.bottom)}，锚点离顶栏 ${Math.round(a.top - t.bottom)}`;
    }), { message: `${label}：切到日结单后` }).toBe('二级菜单上沿离顶栏 0，锚点离顶栏 0');
    await expect(nav.getByText('佣金明细', { exact: true })).toBeVisible();
    await ctx.close();
  });

  test(`没有二级菜单的页（后台客户列表）${width} 宽：滚到底页头贴在顶栏下方、看得见（crm-sticky-tabs#1）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 800 } });
    const page = await ctx.newPage();
    await admin(page, ['KH-01'], {
      '/api/admin/customers': { items: range(N).map(custRow), total: N, size: 50, next: null, stats: { verified: N, ...R } },
      '/api/admin/customers/tags': { items: [], total: 0, size: 50, next: null },
      '/api/admin/customers/sales-options': { items: [], dstFreeze: false },
    }, '/customers');
    const label = `客户列表 ${width}`;
    await expect(page.getByText(`客户${N}`, { exact: true }).first()).toBeAttached();
    await toBottom(page, label);
    await pinnedBelow(page, '.page-head', '.topbar', label);
    await expect(page.locator('.page-head h1')).toBeInViewport();
    await ctx.close();
  });

  test(`没有二级菜单的页（门户 IB 名下客户）${width} 宽：滚到底页头贴在门户顶栏下方、看得见（crm-sticky-tabs#1）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 800 } });
    const page = await ctx.newPage();
    await page.addInitScript(() => localStorage.setItem('crm-portal-lang', 'zh-CN'));
    await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: { customerNo: 'C8M3QZ7KD2X6', email: 'demo@example.invalid', country: 'SG', status: 'ACTIVE',
      kycLocked: false, mainBalance: '0.00', name: LONG, referrer: null, accountManager: null, lang: 'zh', isIb: true } }));
    await page.route('**/api/ping', (r) => r.fulfill({ json: { serverDay: '2026-12-10', serverOffsetHours: 2 } }));
    await page.route('**/api/portal/notices/unread', (r) => r.fulfill({ json: { unread: 0 } })); // 门户外壳每页都问未读消息数（红点）
    await page.route((u) => u.pathname === '/api/portal/ib/customers', (r) => r.fulfill({ json: { items: range(N).map(ibCust), stats: { accounts: N, direct: N, viaSub: 0 } } }));
    await page.goto('/ib/clients');
    const label = `门户名下客户 ${width}`;
    await expect(page.getByText(String(5100500 + N), { exact: true }).first()).toBeAttached();
    await toBottom(page, label);
    await pinnedBelow(page, '.page-head', '.ptop', label);
    await expect(page.locator('.page-head h1')).toBeInViewport();
    await ctx.close();
  });
}

test('切换时不和用户抢滚动：点已选中的标签不动；切换后用户自己滚（脚本设滚动位置 = 拖滚动条 / 触控板惯性，没有滚轮事件）就停（crm-sticky-tabs#2 审查 🟡2）', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 800 } });
  const page = await ctx.newPage();
  await admin(page, ['FY-05'], {
    '/api/admin/commission/items': { items: range(N).map(commRow), total: N, size: 20, next: null, stats: { items: N, deals: N, amount: '49382.40', ...R } },
  }, '/commission');
  // 日结单晚 400 毫秒回来：用户在这段时间里自己滚
  await page.route((u) => u.pathname === '/api/admin/commission/settlements', async (r) => {
    await new Promise((x) => setTimeout(x, 400));
    await r.fulfill({ json: { items: range(N).map(settleRow), total: N, size: 20, next: null, stats: { settlements: N, amount: '720.00', frozen: 0, ...R } } });
  });
  const nav = page.getByTestId('sub-nav');
  await expect(page.getByText(/IB7Q2M9K4D1X/).first()).toBeVisible();
  await toBottom(page, '不抢滚动');
  const y0 = await page.evaluate(() => window.scrollY);
  await nav.getByText('佣金明细', { exact: true }).click();
  await page.waitForTimeout(300);
  expect(await page.evaluate(() => window.scrollY), '点已选中的"佣金明细"，页面被滚动了').toBe(y0);
  await nav.getByText('日结单', { exact: true }).click();
  await page.evaluate(() => window.scrollTo(0, 0));
  await expect(page.getByText(/IB7Q2M9K0001/).first()).toBeAttached();
  await page.waitForTimeout(1700);
  expect(await page.evaluate(() => window.scrollY), '用户滚回顶上以后，又被拉回"二级菜单贴顶"的位置').toBe(0);
  await ctx.close();
});

/** 背景色的 alpha（rgb(...) 是 1；rgba(…, a) 取 a；transparent 是 0） */
async function bgAlpha(page: Page, sel: string): Promise<string> {
  return page.locator(sel).first().evaluate((n) => {
    const c = getComputedStyle(n).backgroundColor;
    const m = c.match(/rgba?\(([^)]*)\)/);
    const parts = m ? m[1].split(/[ ,/]+/).filter(Boolean) : [];
    return `${parts.length === 4 ? Number(parts[3]) : c === 'transparent' ? 0 : 1}（${c}）`;
  });
}

for (const theme of ['light', 'dark'] as const) {
  test(`固定区域实底（${theme}）：后台顶栏、二级菜单、页头，门户顶栏、页头、手机底部导航背景都不透明（alpha = 1），没有毛玻璃（crm-sticky-tabs#2 / #3，Amos"同意改成 实底""底部导航也改成实底"）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 800 } });
    const page = await ctx.newPage();
    await page.addInitScript((th) => { localStorage.setItem('crm-admin-theme', th); localStorage.setItem('crm-portal-theme', th); }, theme);
    await admin(page, ['FY-05'], {
      '/api/admin/commission/items': { items: range(N).map(commRow), total: N, size: 20, next: null, stats: { items: N, deals: N, amount: '49382.40', ...R } },
    }, '/commission');
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(page.getByTestId('sub-nav')).toBeVisible();
    for (const sel of ['.topbar', '[data-testid="sub-nav"]']) expect(await bgAlpha(page, sel), `后台 ${theme}：${sel} 背景透明度`).toMatch(/^1（/);
    expect(await page.locator('.topbar').evaluate((n) => getComputedStyle(n).backdropFilter), `后台 ${theme}：顶栏还有毛玻璃`).toBe('none');
    await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: { customerNo: 'C8M3QZ7KD2X6', email: 'demo@example.invalid', country: 'SG', status: 'ACTIVE',
      kycLocked: false, mainBalance: '0.00', name: LONG, referrer: null, accountManager: null, lang: 'zh', isIb: true } }));
    await page.route('**/api/ping', (r) => r.fulfill({ json: { serverDay: '2026-12-10', serverOffsetHours: 2 } }));
    await page.route('**/api/portal/notices/unread', (r) => r.fulfill({ json: { unread: 0 } })); // 门户外壳每页都问未读消息数（红点）
    await page.route((u) => u.pathname === '/api/portal/ib/customers', (r) => r.fulfill({ json: { items: range(3).map(ibCust), stats: { accounts: 3, direct: 3, viaSub: 0 } } }));
    await page.goto('/ib/clients');
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(page.locator('.page-head h1')).toBeVisible();
    for (const sel of ['.ptop', '.page-head']) expect(await bgAlpha(page, sel), `门户 ${theme}：${sel} 背景透明度`).toMatch(/^1（/);
    expect(await page.locator('.ptop').evaluate((n) => getComputedStyle(n).backdropFilter), `门户 ${theme}：顶栏还有毛玻璃`).toBe('none');
    // 手机宽度才有底部导航（crm-sticky-tabs#3）
    await page.setViewportSize({ width: 390, height: 800 });
    await expect(page.getByTestId('tabbar')).toBeVisible();
    expect(await bgAlpha(page, '[data-testid="tabbar"]'), `门户 ${theme}：底部导航背景透明度`).toMatch(/^1（/);
    expect(await page.getByTestId('tabbar').evaluate((n) => getComputedStyle(n).backdropFilter), `门户 ${theme}：底部导航还有毛玻璃`).toBe('none');
    await ctx.close();
  });
}
