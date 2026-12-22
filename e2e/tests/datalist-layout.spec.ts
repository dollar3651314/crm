import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 通用列表组件 DataList（第 1 批 D4-2，任务书 D4-a2）在真浏览器里：1280 / 1440 / 390 三个宽度、没空格的长串、往回翻、筛选回第 1 页；
// 员工列表的"数据范围"一列和筛选。页面、样式、Nginx 是真的；接口换成固定数据（要凑 3 页、长串、各种数据范围，真库里一次凑不齐）。
// 示例页 /admin/_examples/list 只进开发、测试构建，e2e 对的是生产构建，所以这里对审计日志、通知中心两个真页面量（它们都用 DataList）。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08'], dataScope: 'ALL' };
const LONG_EN = 'WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces';
const C1 = '1765357200000_91';
const C2 = '1765357100000_81';
const WIDTHS = [1280, 1440, 390];

const notice = (id: number) => ({
  id,
  type: ['APPROVAL', 'FUNDS', 'SECURITY'][id % 3],
  event: 'E-39',
  params: JSON.stringify({ no: `APR-20261210-${String(id).padStart(4, '0')}`, type: 'TEST', typeZh: '测试审批', typeEn: 'Test approval', result: id % 2 ? 'APPROVED' : 'REJECTED', reason: id % 2 ? undefined : `资料不全：${LONG_EN}` }),
  objectType: 'approval',
  objectId: String(id),
  at: `2026-12-10 09:${String(59 - id).padStart(2, '0')}:00`,
  read: id > 3,
});
/** 3 页（10 + 10 + 3）：按 after 给哪一页 */
function noticePage(after: string | null) {
  const [from, n, next] = after === C1 ? [11, 10, C2] : after === C2 ? [21, 3, null] : [1, 10, C1];
  return { items: Array.from({ length: n }, (_, i) => notice(from + i)), total: 23, size: 10, next, stats: { all: 23, unread: 3, today: 5, from: null, to: '2026-12-10' } };
}
const audit = (id: number) => ({
  id,
  at: `2026-12-10 09:${String(59 - id).padStart(2, '0')}:00`,
  actorType: 'STAFF',
  actorId: 7,
  actorName: `Supervisor${LONG_EN}`,
  category: '账号与权限',
  objectType: 'staff',
  objectId: `${id}`,
  objectName: `${LONG_EN}${id}`,
  action: '禁用',
  before: `{"status":"ACTIVE","note":"${LONG_EN}"}`,
  after: '{"status":"DISABLED","sessionsRevoked":3,"approvalsReleased":12}',
  extra: null,
  ip: '203.0.113.45',
  reason: `已核对 ${LONG_EN}`,
  highRisk: true,
});
const AUDIT = { items: Array.from({ length: 10 }, (_, i) => audit(i + 1)), total: 12, size: 10, next: C1, stats: { records: 12, today: 3, highRisk: 12, idViews: 0, from: '2026-11-11', to: '2026-12-10' } };
const staff = (id: number, dataScope: string) => ({
  id, name: `Staff ${id}`, email: `staff${id}@example.test`, roleId: 4, roleName: id % 2 ? 'CustomerServiceSupervisorAPACNightShift' : '财务', roleCode: 'fn', status: 'ACTIVE', has2fa: true,
  resetPending: false, resetExpired: false, lastLoginAt: '2026-12-09 10:00', createdAt: '2026-12-01 09:00', self: false, canReset2fa: true, canResendInvite: false,
  canDisable: true, canRestore: false, canChangeRole: true, lastSuperAdmin: false, dataScope,
});
const STAFF = [staff(1, 'ALL'), staff(2, 'TEAM'), staff(3, 'OWN'), staff(4, 'TEAM')];

/** 打开页面；返回这一路发过的列表请求网址（看 after、筛选参数） */
async function open(page: Page, lang: 'zh-CN' | 'en', path: string): Promise<string[]> {
  const seen: string[] = [];
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 3 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/roles', (r) => r.fulfill({ json: [] }));
  await page.route('**/api/admin/audit/options*', (r) => r.fulfill({ json: { categories: ['账号与权限'], actors: [], actions: ['禁用'] } }));
  await page.route((u) => u.pathname === '/api/admin/notices', (r) => {
    const u = new URL(r.request().url());
    seen.push(u.search);
    return r.fulfill({ json: noticePage(u.searchParams.get('after')) });
  });
  await page.route((u) => u.pathname === '/api/admin/audit', (r) => r.fulfill({ json: AUDIT }));
  await page.route((u) => u.pathname === '/api/admin/staff', (r) => {
    const u = new URL(r.request().url());
    seen.push(u.search);
    const want = u.searchParams.get('dataScope');
    return r.fulfill({ json: want ? STAFF.filter((s) => s.dataScope === want) : STAFF });
  });
  await page.goto(`/admin${path}`);
  return seen;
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

/** 这一页的行：手机是卡片，宽屏是表格行 */
const items = (page: Page, width: number) => (width === 390 ? page.getByTestId('nt-card') : page.locator('.nt-table tbody tr.ant-table-row'));

for (const width of WIDTHS) {
  test(`DataList 往回翻 ${width} 宽：1 → 2 → 3 页，"上一页"用记住的第 2 页游标、显示第 2 / 3 页；换筛选回第 1 页（不带 after）；整页不横滑`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 900 } });
    const page = await ctx.newPage();
    const seen = await open(page, 'zh-CN', '/notices');
    const label = (p: string) => `${width} / ${p}`;
    const total = page.getByTestId('pager-total');
    await expect(items(page, width)).toHaveCount(10);
    await expect(total).toHaveText('共 23 条 · 第 1 / 3 页');
    await page.getByTestId('pager-next').click();
    await expect(total).toHaveText('共 23 条 · 第 2 / 3 页');
    await expect(page.getByTestId('pager-first')).toHaveCount(0);
    await page.getByTestId('pager-next').click();
    await expect(total).toHaveText('共 23 条 · 第 3 / 3 页');
    await expect(items(page, width)).toHaveCount(3);
    await expect(page.getByTestId('pager-first')).toBeVisible();
    await expect(page.getByTestId('pager-next')).toBeDisabled();
    const before = seen.filter((s) => s.includes(`after=${C1}`)).length;
    await page.getByTestId('pager-prev').click();
    await expect(total).toHaveText('共 23 条 · 第 2 / 3 页');
    await expect(items(page, width)).toHaveCount(10);
    expect(seen.filter((s) => s.includes(`after=${C1}`)).length, label('往回翻用的是第 2 页的游标')).toBe(before + 1);
    await expect(page.getByTestId('pager-next')).toBeEnabled();
    await inside(page, '[data-testid=pager] > *', width, label('分页条'));
    await noPageScroll(page, label('第 2 页'));
    // 第 2 页上换"已读"筛选：回第 1 页，请求不带 after
    if (width === 390) await page.getByTestId('filters-toggle').click();
    await page.getByRole('combobox', { name: '状态', exact: true }).click();
    await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)').getByTitle('未读', { exact: true }).click();
    await expect(total).toHaveText('共 23 条 · 第 1 / 3 页');
    const last = seen[seen.length - 1];
    expect(last, label('换筛选后的请求')).toContain('read=unread');
    expect(last, label('换筛选后的请求')).not.toContain('after=');
    await ctx.close();
  });
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of WIDTHS) {
    test(`DataList 长串 ${width} 宽（${lang}）：审计日志、通知中心里没空格的长英文不撑宽表格或卡片，整页不横滑，统计、筛选条、分页条在屏幕内`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await open(page, lang, '/audit');
      if (width === 390) {
        await expect(page.getByTestId('au-card')).toHaveCount(10);
        await inside(page, '.au-card', width, label('审计卡片'));
        await inside(page, '.au-card > *', width, label('审计卡片里的行'));
      } else {
        await expect(page.locator('.au-table tbody tr.ant-table-row')).toHaveCount(10);
        // PR #27 联合审查 🔴1：宽屏有长串的行时"改了什么""原因"被挤成一两个字宽、逐字竖排——通用排版检查（词不拆两行、格子 ≥ 56px、
        // 不超出格子、正文不被挤成竖条）放在"不横滑"之前，单独就能让变异变红（第 3 轮复审：要不靠表头、不靠语言）
        await expectNoLayoutProblems(page, label('审计日志排版'));
        // 审计列多：表格只许在自己的容器里横滑（D3 方案），容器在屏幕内
        await inside(page, '.tbl-wrap', width, label('审计表格容器'));
        // PR #27 第 3 轮复审 🟡B：1280 / 1440 宽六列都看得全，容器和表格都不横滑（以前 1280 宽"原因"一半在可视区外）
        for (const sel of ['.au-table .ant-table-content', '.tbl-wrap']) {
          const [sw, cw] = await page.locator(sel).first().evaluate((el) => [el.scrollWidth, el.clientWidth]);
          expect(sw, label(`审计表格 ${sel} 内容宽 ${sw} 超过可见宽 ${cw}，要横滑`)).toBeLessThanOrEqual(cw);
        }
        await expect(page.locator('.au-table thead th')).toHaveCount(6);
        await inside(page, '.au-table thead th', width, label('审计表头（六列都在屏幕内）'));
      }
      if (width === 390) await expectNoLayoutProblems(page, label('审计日志排版'));
      await inside(page, width === 390 ? '.kpi-line' : '.lstats .kpi', width, label('审计统计'));
      await inside(page, '[data-testid=pager] > *', width, label('审计分页条'));
      await noPageScroll(page, label('审计日志'));

      await page.goto('/admin/notices');
      await expect(items(page, width)).toHaveCount(10);
      if (width === 390) {
        await inside(page, '.nt-card > *', width, label('通知卡片里的行'));
      } else {
        const box = page.locator('.nt-table .ant-table-content').first();
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`通知表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
        await inside(page, '.nt-table tbody tr.ant-table-row td', width, label('通知单元格'));
      }
      if (width === 390) await page.getByTestId('filters-toggle').click();
      await inside(page, '.filters:not([hidden]) > *', width, label('通知筛选条'));
      await noPageScroll(page, label('通知中心'));
      await expectNoLayoutProblems(page, label('通知中心排版'));
      await ctx.close();
    });
  }
}

for (const width of WIDTHS) {
  test(`员工列表"数据范围" ${width} 宽：宽屏多一列（全部 / 本团队 / 名下）、表格不横滑、按钮在屏幕内；手机每人一张卡片；词不拆两行、格子不过窄；按数据范围筛发 dataScope`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 900 } });
    const page = await ctx.newPage();
    const seen = await open(page, 'zh-CN', '/staff');
    const label = (p: string) => `${width} / ${p}`;
    // PR #27 联合审查 🟡1：手机（≤ 860）每人一张卡片（LB-13），以前 4 列小号表格的表头、状态、2FA 被逐字折断
    const rowsOf = () => (width === 390 ? page.getByTestId('staff-card') : page.locator('.staff-table tbody tr.ant-table-row'));
    await expect(rowsOf()).toHaveCount(4);
    if (width === 390) {
      await expect(page.locator('.staff-table')).toHaveCount(0);
      await expect(page.getByTestId('scope-cell')).toHaveText(['全部', '本团队', '名下', '本团队']);
      await inside(page, '.staff-card', width, label('员工卡片'));
      await inside(page, '.staff-card > *', width, label('员工卡片里的行'));
    } else {
      const box = page.locator('.staff-table .ant-table-content, .staff-table .ant-table-body').first();
      const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
      expect(sw, label(`员工表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
      await expect(page.locator('.staff-table thead th')).toHaveCount(8);
      await expect(page.locator('.staff-table thead th').nth(4)).toHaveText('数据范围');
      await expect(page.getByTestId('scope-cell')).toHaveText(['全部', '本团队', '名下', '本团队']);
      await inside(page, '.staff-table tbody td:last-child button', width, label('按钮'));
    }
    await inside(page, '[data-testid=scope-filter]', width, label('数据范围筛选'));
    await page.getByRole('combobox', { name: '数据范围', exact: true }).click();
    await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)').getByTitle('本团队', { exact: true }).click();
    await expectNoLayoutProblems(page, label('员工列表排版（筛选前）'));
    await expect(rowsOf()).toHaveCount(2);
    expect(seen[seen.length - 1], label('筛选请求')).toBe('?dataScope=TEAM');
    await noPageScroll(page, label('员工列表'));
    await ctx.close();
  });
}
