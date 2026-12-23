import { expect, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 通知中心、审计日志（第 1 批 D3a）在手机 390 和宽屏 1440、中文和英文下的实际排版：页面、样式、Nginx 是真的；接口换成固定数据
// （要凑出长英文、长 JSON、各种类别和经办人，真库里一次凑不齐）。核对：整页不横滑；统计、筛选条在屏幕内；
// 通知表格不横滑；审计表格列多，宽屏只许在自己的容器里横滑（D3 方案）；390 宽审计改成卡片（PR #18 产品审查 🟡2），卡片不横滑；
// 第 1 批 D4-2 两页改用 DataList 后，390 宽通知也是每条一张卡片（LB-13），卡片不横滑。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08'] };
const LONG_EN = 'WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces';
const notice = (id: number, over: object = {}) => ({
  id,
  type: ['APPROVAL', 'FUNDS', 'SECURITY'][id % 3],
  event: 'E-39',
  params: JSON.stringify({ no: `APR-20261210-${String(id).padStart(4, '0')}`, type: 'TEST', typeZh: '测试审批', typeEn: 'Test approval', result: id % 2 ? 'APPROVED' : 'REJECTED', reason: id % 2 ? undefined : `资料不全：${LONG_EN}` }),
  objectType: 'approval',
  objectId: String(id),
  at: `2026-12-10 09:${String(59 - id).padStart(2, '0')}:00`,
  read: id > 3,
  ...over,
});
const NOTICES = { items: Array.from({ length: 10 }, (_, i) => notice(i + 1)), total: 23, size: 10, next: '1765357200000_14', stats: { all: 23, unread: 3, today: 5, from: '2026-11-11', to: '2026-12-10' } };
// 示例要前后一致（PR #18 产品审查 🟢13）：禁用的是员工、释放的是审批单；第 10 条是以后的资金类动作（对照表里还没有），显示原文 + "原始值"
const audit = (id: number) => {
  const staff = id % 2 === 1;
  const future = id === 10;
  return {
    id,
    at: `2026-12-10 09:${String(59 - id).padStart(2, '0')}:00`,
    actorType: ['STAFF', 'SYSTEM', 'SERVER_CMD'][id % 3],
    actorId: id % 3 ? null : 7,
    actorName: ['Customer Service Supervisor K2', '系统·定时器', '服务器命令·ops'][id % 3],
    category: future ? '资金' : staff ? '账号与权限' : '审批',
    objectType: future ? 'withdrawal' : staff ? 'staff' : 'approval',
    objectId: `${id}`,
    objectName: future ? null : staff ? `${LONG_EN}${id}` : `APR-20261210-${String(id).padStart(4, '0')}`,
    action: future ? '标完成' : staff ? '禁用' : '释放',
    before: future ? '{"status":"PAYING"}' : staff ? `{"status":"ACTIVE","note":"${LONG_EN}"}` : '{"status":"CLAIMED"}',
    after: future ? '{"status":"DONE"}' : staff ? '{"status":"DISABLED","sessionsRevoked":3,"approvalsReleased":12}' : '{"status":"PENDING","why":"TIMEOUT","from":"Customer Service Supervisor K2"}',
    extra: id === 5 ? `{"api":"POST /api/admin/staff/12/disable/${LONG_EN}","perm":"XT-01"}` : null,
    ip: '203.0.113.45',
    reason: staff ? `已核对 TopUP 记录 ${LONG_EN}` : null,
    highRisk: staff,
  };
};
const AUDIT = { items: Array.from({ length: 10 }, (_, i) => audit(i + 1)), total: 512, size: 10, next: '1765357200000_11', stats: { records: 512, today: 31, highRisk: 7, idViews: 2, from: '2026-11-11', to: '2026-12-10' } };
const OPTS = { categories: ['账号与权限', '客户资料', '证件查看', '审批', '资金', '返佣', 'IB 结构', '销售', '风控', '系统'], actors: [{ value: 'STAFF:7', type: 'STAFF', name: 'Customer Service Supervisor K2' }], actions: ['禁用', '释放'] };

async function openMocked(page: Page, lang: 'zh-CN' | 'en', path: string, theme?: 'light' | 'dark') {
  await page.addInitScript(([l, t]) => {
    localStorage.setItem('crm-admin-lang', l);
    if (t) localStorage.setItem('crm-admin-theme', t);
  }, [lang, theme ?? '']);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 2, mine: 2 } }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 3 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route((u) => u.pathname === '/api/admin/notices', (r) => r.fulfill({ json: NOTICES }));
  await page.route((u) => u.pathname === '/api/admin/audit', (r) => r.fulfill({ json: AUDIT }));
  await page.route('**/api/admin/audit/options*', (r) => r.fulfill({ json: OPTS }));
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
  for (const width of [390, 1440]) {
    test(`通知中心排版 ${width} 宽（${lang}）：统计、筛选条、表格在屏幕内、不横滑（第 1 批 D3a）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await openMocked(page, lang, '/notices');
      // 第 1 批 D4-2 改用 DataList：390 宽每条一张卡片（LB-13），宽屏照旧是表格；条数、未读数的断言两边一样
      if (width === 390) {
        await expect(page.getByTestId('nt-card')).toHaveCount(10);
        await expect(page.locator('.nt-card.nt-unread')).toHaveCount(3);
        await expect(page.locator('.nt-table')).toHaveCount(0);
      } else {
        await expect(page.locator('.nt-table tbody tr.ant-table-row')).toHaveCount(10);
        await expect(page.locator('.nt-table tbody tr.nt-unread')).toHaveCount(3);
      }
      await inside(page, width === 390 ? '.kpi-line' : '.lstats .kpi', width, label('统计'));
      if (width === 390) {
        await expect(page.locator('#nt-filters')).toBeHidden();
        await page.getByTestId('filters-toggle').click();
      }
      await inside(page, '.filters:not([hidden]) > *', width, label('筛选条'));
      await inside(page, '.topbar .bell', width, label('铃铛'));
      await noPageScroll(page, label('通知中心'));
      // 词不拆两行、格子不过窄（PR #27 联合审查：通用排版检查，support/layout.ts）
      await expectNoLayoutProblems(page, label('通知中心排版'));
      if (width === 390) {
        // 卡片和卡片里的每一块（类型 + 时间、内容、状态）都在屏幕内：没空格的长英文驳回原因换行，不撑宽
        await inside(page, '.nt-card', width, label('卡片'));
        await inside(page, '.nt-card > *', width, label('卡片里的行'));
        const [sw, cw] = await page.locator('.nt-cards').evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`卡片列表内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
      } else {
        const box = page.locator('.nt-table .ant-table-content').first();
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
        await inside(page, '.nt-table tbody tr.ant-table-row td', width, label('单元格'));
      }
      await inside(page, '[data-testid=pager]', width, label('分页条'));
      await ctx.close();
    });

    test(`审计日志排版 ${width} 宽（${lang}）：整页不横滑；宽屏表格只在自己的容器里横滑，390 宽每条一张卡片（第 1 批 D3a）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await openMocked(page, lang, '/audit');
      if (width === 390) {
        await expect(page.getByTestId('au-card')).toHaveCount(10);
        await expect(page.locator('.au-table')).toHaveCount(0);
      } else {
        await expect(page.locator('.au-table tbody tr.ant-table-row')).toHaveCount(10);
      }
      await expect(page.getByTestId('high-risk')).toHaveCount(5);
      // 原始值：5 行改前里的 note（不认识的字段）+ 第 10 条的动作、对象类型、改前、改后
      await expect(page.getByTestId('raw')).toHaveCount(9);
      await inside(page, width === 390 ? '.kpi-line' : '.lstats .kpi', width, label('统计'));
      if (width === 390) {
        await expect(page.locator('#au-filters')).toBeHidden();
        await page.getByTestId('filters-toggle').click();
      }
      await inside(page, '.filters:not([hidden]) > *', width, label('筛选条'));
      await noPageScroll(page, label('审计日志'));
      await expectNoLayoutProblems(page, label('审计日志排版'));
      await inside(page, '[data-testid=pager]', width, label('分页条'));
      if (width === 390) {
        // 卡片：第一行做了什么 + ★，卡片和里面的每一行都在屏幕内（长英文换行，不撑宽）
        await inside(page, '.au-card', width, label('卡片'));
        await inside(page, '.au-card > *', width, label('卡片里的行'));
        await inside(page, '.au-card .au-diff > *', width, label('改了什么'));
        await expect(page.getByTestId('au-card').first().locator('.au-card-1')).toContainText(lang === 'en' ? 'Disable staff' : '禁用员工');
      } else {
        await inside(page, '.tbl-wrap', width, label('表格容器'));
        // 表格容器自己能横滑到最后一列（"原因"）
        const scroller = page.locator('.au-table .ant-table-content').first();
        await scroller.evaluate((el) => (el.scrollLeft = el.scrollWidth));
        const last = page.locator('.au-table thead th').last();
        await expect(last).toBeInViewport();
      }
      await ctx.close();
    });
  }
}
