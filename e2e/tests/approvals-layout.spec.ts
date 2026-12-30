import { expectPinnedHeadShort } from '../support/layout';
import { expect, test, type Page } from '../support/fixtures';

// 审批中心（第 1 批 D2）在手机 390 和宽屏 1440、中文和英文下的实际排版：页面、样式、Nginx 是真的；"我是谁"和审批接口换成固定数据
// （要凑出长"审什么"、没空格的长英文、已超时 / 快到期 / 已挂起 / 别人审核中这些状态，真库里一次凑不齐）。
// 核对：整页不横滑；统计卡、筛选条在屏幕内；宽屏每行的"去审"不用横向滚动就看得到（做法 02 C45）；
// 详情页的"通过 / 驳回 / 放弃领取"打开就在窗口里（C79，手机 390×844、笔记本 1366×768）。

const K = { staffId: 7, name: '客服K1', superAdmin: false, testAdmin: false, perms: ['SP-01'] };
const LONG_EN = 'WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces';
const row = (id: number, over: object = {}) => ({
  id,
  no: `APR-20261209-${String(id).padStart(4, '0')}`,
  type: 'TEST',
  typeName: { zh: '测试审批', en: 'Test approval' },
  summary: id % 2 ? `出金 1,200.00 USDT · TRC20 · 新地址（只提示）· 客户 王小明 C10021 第 ${id} 张` : LONG_EN,
  initiatorType: id % 3 ? 'STAFF' : 'CUSTOMER',
  initiatorName: id % 3 ? '发起人I' : 'Nguyen Van An',
  createdAt: '2026-12-09 10:00:00',
  status: 'PENDING',
  claimedByName: null,
  claimedByMe: false,
  due: { state: 'NORMAL', seconds: 20 * 3600, deadline: '2026-12-10 10:00:00' },
  finishedAt: null,
  canAct: true,
  ...over,
});
const ROWS = [
  row(1, { due: { state: 'RED', seconds: -5 * 3600 - 60, deadline: '2026-12-09 05:00:00' } }),
  row(2, { due: { state: 'ORANGE', seconds: 3 * 3600 + 30 * 60, deadline: '2026-12-09 13:30:00' } }),
  row(3, { status: 'CLAIMED', claimedByName: '客服K1', claimedByMe: true }),
  row(4, { status: 'CLAIMED', claimedByName: 'Customer Service Supervisor K2', canAct: false, why: 'CLAIMED_BY_OTHER' }),
  row(5, { status: 'SUSPENDED', canAct: false, why: 'SUSPENDED' }),
  row(6, { canAct: false, why: 'SELF_CUSTOMER' }), // 6 号是客户提交的（id % 3 == 0）：原因是"不能审自己作为客户的单"（产品审查 🟢4）
  row(7, { status: 'REJECTED', due: null, finishedAt: '2026-12-09 11:00:00', canAct: false, why: 'FINISHED' }),
];
const LIST = { rows: ROWS, types: [{ type: 'TEST', zh: '测试审批', en: 'Test approval' }], limit: 500, claimMinutes: 30, canCreateTest: true };
const DETAIL = {
  ...ROWS[2],
  summary: `${LONG_EN}：出金 8,000.00 USDT（大额）· TRC20 · 客户有欠款 25.00`,
  refId: 'W0016',
  resultReason: null,
  canWithdraw: false,
  suspends: [],
  claimMinutes: 30,
  claimUntil: '2026-12-09 10:31:00',
  isTest: true,
  history: [
    { at: '2026-12-09 10:00:00', actor: '发起人I', actorType: 'STAFF', action: '新建', after: '{}' },
    { at: '2026-12-09 10:01:00', actor: '客服K1', actorType: 'STAFF', action: '领取', after: '{}' },
  ],
};

async function open(page: Page, lang: 'zh-CN' | 'en', path: string, urls: string[] = []) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: K }));
  // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 4, mine: 5 } }));
  // B6-9b（L4）：按提交时间段查时回起止；"我的待办"另回早于时间段的单数（顶部提示一行，主会话 12-22 定）。记下列表请求核对首次带 span=30d
  await page.route((u) => u.pathname === '/api/admin/approvals', (r) => {
    urls.push(r.request().url());
    const mine = new URL(r.request().url()).searchParams.get('tab') === 'mine';
    return r.fulfill({ json: { ...LIST, from: '2026-11-11', to: '2026-12-10', ...(mine ? { olderMine: 12 } : {}) } });
  });
  await page.route('**/api/admin/approvals/3', (r) => r.fulfill({ json: DETAIL }));
  await page.goto(`/admin${path}`);
}

async function noPageScroll(page: Page, label: string) {
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
}

async function inside(page: Page, sel: string, width: number, label: string) {
  const els = page.locator(sel);
  const n = await els.count();
  expect(n, `${label}：没找到 ${sel}`).toBeGreaterThan(0);
  for (let i = 0; i < n; i++) {
    const b = (await els.nth(i).boundingBox())!;
    expect(b.x, `${label}：${sel} 第 ${i + 1} 个左边出界`).toBeGreaterThanOrEqual(0);
    expect(b.x + b.width, `${label}：${sel} 第 ${i + 1} 个右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
  }
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1280, 1440]) {
    test(`审批中心排版 ${width} 宽（${lang}）：时间下拉默认近 30 天、首次请求带 span=30d（B6-9b）；统计卡、筛选条、表格在屏幕内、不横滑；宽屏每行"去审"不用横向滚动（第 1 批 D2）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      const urls: string[] = [];
      await open(page, lang, '/approvals?tab=all', urls);
      await expect(page.locator('.apr-table tbody tr.ant-table-row')).toHaveCount(ROWS.length);
      await expect(page.getByTestId('range-hint')).toHaveCount(1);
      expect(urls[0] && new URL(urls[0]).searchParams.get('span'), label('首次请求带 span')).toBe('30d');
      await inside(page, '[data-testid=range-hint]', width, label('范围提示'));
      // B6-9b 加 1280 宽第一次跑就发现：来源列显示键名 apr.src.STAFF（第 2 批把 apr.src 换成了客户来源的四个值），1280 英文整页横滑 19px
      await expect(page.locator('.apr-table')).not.toContainText('apr.src.');
      await expect(page.getByTestId('kpi-overdue').locator('.v')).toHaveText('1');
      // 手机：统计是一行小字、筛选收在"筛选"按钮后面（产品审查 PR #17 🟡2）；宽屏是统计卡、筛选条
      await inside(page, width === 390 ? '.kpi-line' : '.lstats .kpi', width, label('统计'));
      if (width === 390) {
        await expect(page.locator('#apr-filters')).toBeHidden();
        await page.getByTestId('filters-toggle').click();
        await expect(page.locator('#apr-filters')).toBeVisible();
      }
      await expect(page.getByTestId('span')).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
      await inside(page, '.filters:not([hidden]) > *', width, label('筛选条'));
      await inside(page, '.tabs a', width, label('标签页'));
      await noPageScroll(page, label('列表'));
      const box = page.locator('.apr-table .ant-table-content, .apr-table .ant-table-body').first();
      const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
      expect(sw, label(`表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
      await inside(page, '.apr-table tbody tr.ant-table-row td', width, label('单元格'));
      if (width >= 1280) {
        await inside(page, '.apr-table tbody .ant-btn', width, label('"去审"按钮'));
        await expect(page.locator('.apr-table tbody .ant-btn')).toHaveCount(3);
      }
      // 详情
      await page.goto('/admin/approvals/3');
      await expect(page.locator('.pass-bar button')).toHaveCount(3);
      await inside(page, '.apr-card', width, label('详情卡'));
      await inside(page, '.ph-row h1', width, label('详情页头'));
      await noPageScroll(page, label('详情'));
      if (width === 390) console.log(`页头高 ${label('审批详情')}：${await expectPinnedHeadShort(page, label('审批详情页头贴顶'))}`); // crm-sticky-tabs#2 🟡4
      await ctx.close();
    });
  }
}

for (const [w, h] of [[390, 844], [1366, 768]] as const) {
  test(`审批单详情 ${w}×${h}：不滚动就能看到"通过 / 驳回 / 放弃领取"（做法 02 C79）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: w, height: h } });
    const page = await ctx.newPage();
    await open(page, 'zh-CN', '/approvals/3');
    const btns = page.locator('.pass-bar button');
    await expect(btns).toHaveCount(3);
    for (let i = 0; i < 3; i++) {
      const b = (await btns.nth(i).boundingBox())!;
      expect(b.y + b.height, `${w}×${h}：第 ${i + 1} 个按钮下沿 ${Math.round(b.y + b.height)} 超过窗口高 ${h}`).toBeLessThanOrEqual(h);
      expect(b.x + b.width, `${w}×${h}：第 ${i + 1} 个按钮右边出界`).toBeLessThanOrEqual(w);
    }
    await ctx.close();
  });
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const tab of ['mine', 'all'] as const) {
    test(`审批列表 390×844（${lang}，${tab}）：不滚动就能看到第一张单整行（产品审查 PR #17 🟡2）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
      const page = await ctx.newPage();
      await open(page, lang, tab === 'all' ? '/approvals?tab=all' : '/approvals');
      const first = page.locator('.apr-table tbody tr.ant-table-row').first();
      await expect(first).toBeVisible();
      // B6-9b：范围提示、"我的待办"的"另有 N 条早于所选时间段"也在第一屏上面，第一张单仍要整行在第一屏
      await expect(page.getByTestId('range-hint')).toHaveCount(1);
      if (tab === 'mine') await expect(page.getByTestId('older-mine')).toBeVisible();
      const b = (await first.boundingBox())!;
      expect(b.y, `${lang}/${tab}：第一张单上沿 ${Math.round(b.y)}`).toBeGreaterThanOrEqual(0);
      expect(b.y + b.height, `${lang}/${tab}：第一张单下沿 ${Math.round(b.y + b.height)} 超过第一屏 844`).toBeLessThanOrEqual(844);
      expect(await page.evaluate(() => window.scrollY)).toBe(0);
      await ctx.close();
    });
  }
}
