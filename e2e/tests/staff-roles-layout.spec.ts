import { dropdownOption, expect, shownDialog, shownSelectDropdown, test, type Locator, type Page } from '../support/fixtures';
import { expectGoodContrast } from '../support/contrast';
import { expectNoLayoutProblems, expectPinnedHeadShort } from '../support/layout';

// 员工与角色（第 1 批 D1）在手机 390 和宽屏 1440、中文和英文下的实际排版：在真浏览器里量，不只看 CSS 属性。
// 页面、样式、Nginx 都是真的；只把"我是谁"、员工、角色、权限点几个接口换成固定数据（要凑出长角色名、没空格的长英文名、邀请已作废等状态，真库里没有）。
// 核对：整页不横滑；统计卡都在屏幕内（手机两列、宽屏一行四张）；角色表格不横滑、每行的角色名在屏幕内（含没空格、没连字符的长英文角色名：浏览器不会自然断行，只有窄屏的 .role-table 换行规则能让它不撑宽表格）；
// 编辑角色页的权限点模块都在屏幕内（手机一列、宽屏多列）。
// 对着没修的构建跑过、都会失败（PR 里写了结果）：去掉 shell.css 窄屏的 .role-table 换行规则 → 角色列表整页 440～518px；去掉 .ph-row h1 换行规则 → 编辑角色页的页头把整页撑到 486px。
// 宽屏员工表格按内容撑宽（scroll.x = max-content）→ 1280 / 1440 宽表格内容 1236 > 988 / 1148，要横滑才看得到按钮；去掉 .sticky-actions → "保存"在 390×844 下沿 2295、1366×768 下沿 1045，都在窗口外。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08', 'XT-09'] };
const LONG_ROLE = 'CustomerServiceSupervisorAPACNightShift';
const staff = (id: number, status: string, extra: object = {}) => ({
  id, name: `Staff ${id}`, email: `staff${id}@example.test`, roleId: 4, roleName: id % 2 ? LONG_ROLE : '财务', roleCode: 'fn', status, has2fa: status === 'ACTIVE',
  resetPending: false, resetExpired: false, lastLoginAt: '2026-12-09 10:00', createdAt: '2026-12-01 09:00', self: false, canReset2fa: status === 'ACTIVE',
  canResendInvite: status === 'INVITED', canDisable: status === 'ACTIVE', canRestore: status === 'DISABLED', canChangeRole: status === 'ACTIVE' || status === 'INVITED',
  lastSuperAdmin: false, ...extra,
});
const STAFF = [staff(1, 'ACTIVE'), staff(2, 'ACTIVE'), staff(3, 'INVITED'), staff(4, 'DISABLED'), staff(5, 'VOIDED'), staff(6, 'VOIDED')];
const role = (id: number, name: string, extra: object = {}) => ({ id, code: '', name, dataScope: 'ALL', builtin: false, superAdmin: false, status: 'ACTIVE', version: 1, users: 3, permCount: 12, ...extra });
const ROLES = [
  role(1, '超级管理员', { code: 'sa', builtin: true, superAdmin: true, permCount: 72 }),
  role(4, '财务', { code: 'fn', builtin: true, permCount: 20 }),
  role(20, LONG_ROLE, { dataScope: 'TEAM' }),
  role(21, '客户服务主管（亚太区夜班）', { status: 'DISABLED', users: 0, dataScope: 'OWN' }),
];
// 9 个模块，每个几条（有 ★、有长名字），和真的权限点总表一样分组
const GROUPS = ['customer', 'approval', 'funds', 'rebate', 'ib', 'mt5', 'sales', 'risk', 'system'].map((g, i) => ({
  group: g,
  perms: [0, 1, 2, 3].map((k) => ({ code: `P${i}-0${k}`, name: k === 1 ? '重新计算"跳过·数据不完整"的成交（P20）以及一段很长的说明文字' : `权限点 ${i}-${k}`, highRisk: k === 2, assignable: true })),
}));

async function open(page: Page, lang: 'zh-CN' | 'en', path: string, theme: 'light' | 'dark' = 'light') {
  await page.addInitScript(
    ([l, th]) => {
      localStorage.setItem('crm-admin-lang', l);
      localStorage.setItem('crm-admin-theme', th);
    },
    [lang, theme],
  );
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/staff', (r) => r.fulfill({ json: STAFF }));
  await page.route('**/api/admin/roles', (r) => r.fulfill({ json: ROLES }));
  await page.route('**/api/admin/roles/permissions', (r) => r.fulfill({ json: GROUPS }));
  await page.route('**/api/admin/roles/20', (r) => r.fulfill({ json: { ...ROLES[2], perms: ['P0-00', 'P2-01'] } }));
  await page.goto(`/admin${path}`);
}

async function noPageScroll(page: Page, label: string) {
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
}

async function inside(page: Page, sel: string | Locator, width: number, label: string) {
  const els = typeof sel === 'string' ? page.locator(sel) : sel;
  const n = await els.count();
  expect(n, `${label}：没找到 ${sel}`).toBeGreaterThan(0);
  for (let i = 0; i < n; i++) {
    const b = (await els.nth(i).boundingBox())!;
    expect(b.x, `${label}：${sel} 第 ${i + 1} 个左边出界`).toBeGreaterThanOrEqual(0);
    expect(b.x + b.width, `${label}：${sel} 第 ${i + 1} 个右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
  }
  return n;
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1440]) {
    test(`员工与角色排版 ${width} 宽（${lang}）：员工列表统计卡、角色列表、编辑角色页都在屏幕内、不横滑（第 1 批 D1）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;

      // ① 员工列表：统计卡 4 张都在屏幕内；手机两列（第 1、2 张同一行，第 3 张换行），宽屏一行 4 张；"已禁用"是 1（邀请已作废的 2 个不算）
      await open(page, lang, '/staff');
      // 第 1 批 D4-2（PR #27 联合审查 🟡1）：手机每人一张卡片（LB-13），宽屏照旧是表格；人数两边一样精确比
      await expect(width === 390 ? page.getByTestId('staff-card') : page.locator('.ant-table-wrapper tbody tr.ant-table-row')).toHaveCount(STAFF.length);
      await expect(page.getByTestId('kpi-disabled').locator('.v')).toHaveText('1');
      await expect(page.getByTestId('kpi-all')).toContainText(lang === 'en' ? 'Includes 2 voided invites (not counted as disabled)' : '其中 2 个邀请已作废（不算已禁用）');
      await inside(page, '.lstats .kpi', width, label('员工统计卡'));
      await expect(page.locator('.lstats .kpi')).toHaveCount(4);
      const tops = await page.locator('.lstats .kpi').evaluateAll((es) => es.map((e) => Math.round(e.getBoundingClientRect().top)));
      if (width === 390) {
        expect(tops[0], label('手机统计卡第 1、2 张同一行')).toBe(tops[1]);
        expect(tops[2], label('手机统计卡第 3 张换行')).toBeGreaterThan(tops[0]);
      } else {
        expect(new Set(tops).size, label('宽屏统计卡一行')).toBe(1);
      }
      await inside(page, '.tabs a', width, label('标签页'));
      await noPageScroll(page, label('员工列表'));
      const staffBox = page.locator('.staff-table .ant-table-content, .staff-table .ant-table-body').first();
      if (width === 390) {
        // 以前是 4 列小号表格（量表格不横滑）；改成卡片后量每张卡片、卡片里每一行都在屏幕内，并且没有表格
        await expect(page.locator('.staff-table')).toHaveCount(0);
        await inside(page, '.staff-card', width, label('员工卡片'));
        await inside(page, '.staff-card > *', width, label('员工卡片里的行'));
      } else {
        const [sw, cw] = await staffBox.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`员工表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
        // 宽屏：每行有按钮那一列；第 1 批 D4-2 加了"数据范围"一列（7 → 8）
        await expect(page.locator('.staff-table thead th')).toHaveCount(8);
      }

      // 词不拆两行、格子不过窄（PR #27 联合审查：通用排版检查，support/layout.ts）
      await expectNoLayoutProblems(page, label('员工列表排版'));

      // ② 角色列表：表格不横滑（手机）、每行角色名在屏幕内（含没空格的长英文角色名）
      await page.goto('/admin/staff/roles');
      await expect(page.locator('.role-table tbody tr.ant-table-row')).toHaveCount(ROLES.length);
      await inside(page, '.lstats .kpi', width, label('角色统计卡'));
      await noPageScroll(page, label('角色列表'));
      const roleBox = page.locator('.role-table .ant-table-content, .role-table .ant-table-body').first();
      const [rsw, rcw] = await roleBox.evaluate((el) => [el.scrollWidth, el.clientWidth]);
      if (width === 390) {
        expect(rsw, label(`角色表格内容宽 ${rsw} 超过可见宽 ${rcw}`)).toBeLessThanOrEqual(rcw);
        await expect(page.locator('.role-table thead th')).toHaveCount(3);
      } else {
        await expect(page.locator('.role-table thead th')).toHaveCount(6);
      }
      await inside(page, '.role-table tbody tr.ant-table-row td:first-child', width, label('角色名一列'));
      await inside(page, '.role-table thead th', width, label('角色表头'));

      // ③ 编辑角色：权限点模块都在屏幕内；手机一列、宽屏至少两列；整页不横滑
      await page.goto('/admin/staff/roles/20');
      await expect(page.locator('fieldset.pmod')).toHaveCount(GROUPS.length);
      await inside(page, '.ph-row h1', width, label('编辑角色页头（长角色名）'));
      await inside(page, 'fieldset.pmod', width, label('权限点模块'));
      await inside(page, 'fieldset.pmod .pp', width, label('权限点'));
      const lefts = await page.locator('fieldset.pmod').evaluateAll((es) => es.map((e) => Math.round(e.getBoundingClientRect().left)));
      if (width === 390) expect(new Set(lefts).size, label('手机权限点模块一列')).toBe(1);
      else expect(new Set(lefts).size, label('宽屏权限点模块多列')).toBeGreaterThan(1);
      await noPageScroll(page, label('编辑角色'));
      await ctx.close();
    });
  }
}

// 做法 02 C79：主操作按钮在首屏内——编辑角色页 9 个模块很长，"保存"贴在窗口底部，打开就看得到（手机 390×844、375×667，笔记本 1366×768、1280×720）；
// C45：宽屏员工列表不横向滚动就能看到每行的按钮。
for (const [w, h] of [[390, 844], [375, 667], [1366, 768], [1280, 720]] as const) {
  test(`编辑角色页 ${w}×${h}：不滚动就能看到"保存"按钮（做法 02 C79）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: w, height: h } });
    const page = await ctx.newPage();
    await open(page, 'zh-CN', '/staff/roles/20');
    await expect(page.locator('fieldset.pmod')).toHaveCount(GROUPS.length);
    // 页面确实比窗口长（不然这条没意义）
    expect(await page.evaluate(() => document.documentElement.scrollHeight > window.innerHeight)).toBe(true);
    const save = page.getByRole('button', { name: /保\s*存/ });
    const b = (await save.boundingBox())!;
    expect(b.y, `${w}×${h}：保存按钮上沿 ${b.y} 在窗口外`).toBeGreaterThanOrEqual(0);
    expect(b.y + b.height, `${w}×${h}：保存按钮下沿 ${Math.round(b.y + b.height)} 超过窗口高 ${h}`).toBeLessThanOrEqual(h);
    expect(b.x + b.width, `${w}×${h}：保存按钮右边出界`).toBeLessThanOrEqual(w);
    await ctx.close();
  });
}

for (const w of [1280, 1440]) {
  test(`宽屏 ${w} 员工列表：表格不横向滚动，每行的按钮都在屏幕内（做法 02 C45）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: w, height: 900 } });
    const page = await ctx.newPage();
    await open(page, 'en', '/staff');
    await expect(page.locator('.staff-table tbody tr.ant-table-row')).toHaveCount(STAFF.length);
    const box = page.locator('.staff-table .ant-table-content, .staff-table .ant-table-body').first();
    const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
    expect(sw, `${w}：员工表格内容宽 ${sw} 超过可见宽 ${cw}`).toBeLessThanOrEqual(cw);
    await inside(page, '.staff-table tbody td:last-child button', w, `${w} 员工列表的按钮`);
    // 第 3 轮：通用排版检查（英文 1280 宽"最后登录"曾在连字符处折成 3 行）
    await expectNoLayoutProblems(page, `${w} 员工列表排版（en）`);
    await ctx.close();
  });
}

// PR #12 产品审查 🟢3、🟡4：没有权限的页有"回首页"按钮——手机 390、宽屏 1440，中英文下按钮在首屏内、点了回首页。
// 只有 KH-14（发起 IB 升级）的员工直接输 IB 申请的网址：IB 申请只认 SP-08，所以是"没有权限"，菜单里也没有"IB 申请"。
// 对着没修的构建跑过、会失败（PR 里写了结果）：去掉"回首页"按钮 → 找不到按钮。
const KH14 = { staffId: 5, name: 'Sales', superAdmin: false, testAdmin: false, perms: ['KH-01', 'KH-14'] };
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1440]) {
    test(`没有权限页 ${width} 宽（${lang}）："回首页"按钮在首屏内，点了回首页；只有 KH-14 看不到 IB 申请（PR #12 产品审查）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 844 } });
      const page = await ctx.newPage();
      await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
      await page.route('**/api/admin/me', (r) => r.fulfill({ json: KH14 }));
      // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
      await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
      // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
      await page.goto('/admin/ibapps');
      const zh = lang === 'zh-CN';
      await expect(page.getByText(zh ? '没有权限' : "You don't have permission to view this page", { exact: true }).first()).toBeVisible();
      const back = page.getByRole('button', { name: zh ? /回\s*首\s*页/ : 'Back to home' });
      await expect(back, `${lang} / ${width}：没找到"回首页"按钮`).toBeVisible();
      const b = (await back.boundingBox())!;
      expect(b.x, `${lang} / ${width}：回首页按钮左边出界`).toBeGreaterThanOrEqual(0);
      expect(b.x + b.width, `${lang} / ${width}：回首页按钮右边出界`).toBeLessThanOrEqual(width);
      expect(b.y + b.height, `${lang} / ${width}：回首页按钮下沿 ${Math.round(b.y + b.height)} 超过窗口高 844`).toBeLessThanOrEqual(844);
      await noPageScroll(page, `${lang} / ${width} / 没有权限页`);
      // 菜单里没有 IB 申请（手机菜单收在抽屉里：只看 DOM 里有没有这个链接）
      await expect(page.locator('a[href="/admin/ibapps"]')).toHaveCount(0);
      await back.click();
      await expect(page).toHaveURL(/\/admin\/home$/);
      await expect(page.getByRole('button', { name: zh ? /回\s*首\s*页/ : 'Back to home' })).toHaveCount(0);
      await ctx.close();
    });
  }
}

// D1 收尾（PR #12 运维安全审查 🟢4）：原因最多 500 个字，前端输入框和后端同一上限（web/admin/src/config/limits.ts 的 REASON_MAX = Reasons.MAX，C108）。
// 真浏览器里往"禁用"弹窗的原因框粘 600 个字：框里只留 500 个、发给后端的也是 500 个；后端回 400 REASON_TOO_LONG 时弹窗里显示"原因最多 500 个字"。
// 对着没修的构建跑过、会失败（PR 里写了结果）：去掉原因框的 maxLength → 框里是 600 个字。
test('原因框最多 500 个字（D1 收尾 🟢4，前后端同一上限）：粘 600 个字只留 500，发出去的也是 500；后端回 REASON_TOO_LONG 显示"原因最多 500 个字"', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  let sent = -1;
  await page.route('**/api/admin/staff/1/disable', async (r) => {
    sent = [...(r.request().postDataJSON() as { reason: string }).reason].length;
    await r.fulfill({ status: 400, json: { code: 'REASON_TOO_LONG', message: '原因最多 500 个字', max: 500 } });
  });
  await open(page, 'zh-CN', '/staff');
  await page.getByRole('row').filter({ has: page.getByText('Staff 1', { exact: true }) }).getByRole('button', { name: /禁\s*用/ }).click();
  const dialog = await shownDialog(page);
  const box = dialog.locator('textarea');
  await box.fill('字'.repeat(600));
  expect([...(await box.inputValue())].length, '原因框应该只留 500 个字').toBe(500);
  await dialog.getByRole('checkbox').check();
  await dialog.getByRole('button', { name: /禁\s*用/ }).click();
  await expect(dialog.getByTestId('modal-error')).toHaveText('原因最多 500 个字');
  expect(sent, '发给后端的原因应该是 500 个字').toBe(500);
  await ctx.close();
});

// PR #13 产品审查 🟡2：角色已停用的已禁用员工，"恢复"按钮灰掉、旁边写原因（"角色「…」已停用：先到「角色」页重新启用，才能恢复"）。
// 手机 390 在详情页、宽屏 1280 / 1440 在列表行里和详情页：按钮是灰的、原因整段在屏幕内、整页和员工表格都不横滑（长英文角色名也一样）。
// 对着没修的构建跑过、会失败（PR 里写了结果）：没有灰按钮和原因 → 找不到 restore-blocked。
const BLOCKED = staff(7, 'DISABLED', { roleName: LONG_ROLE, canRestore: false, restoreBlocked: 'ROLE_DISABLED' });
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1280, 1440]) {
    test(`角色已停用的员工 ${width} 宽（${lang}）："恢复"灰掉、原因写在旁边且在屏幕内，不横滑（PR #13 产品审查 🟡2）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 844 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
      await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
      // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
      await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
      // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
      await page.route('**/api/admin/staff', (r) => r.fulfill({ json: [...STAFF, BLOCKED] }));
      await page.route('**/api/admin/roles', (r) => r.fulfill({ json: ROLES }));
      await page.route('**/api/admin/staff/7', (r) => r.fulfill({ json: BLOCKED }));
      const zh = lang === 'zh-CN';
      const text = zh ? `角色「${LONG_ROLE}」已停用：先到「角色」页重新启用，才能恢复` : `Role "${LONG_ROLE}" is disabled: re-enable it on the Roles page before restoring`;
      const check = async (where: string) => {
        const hint = page.getByTestId('restore-blocked');
        await expect(hint, label(`${where}没找到原因`)).toHaveText(text);
        const btn = page.locator('button[aria-describedby="restore-blocked-7"]');
        await expect(btn, label(`${where}恢复按钮应该是灰的`)).toBeDisabled();
        await expect(btn).toHaveText(zh ? /恢\s*复/ : 'Restore');
        await inside(page, 'button[aria-describedby="restore-blocked-7"]', width, label(`${where}灰掉的恢复按钮`));
        await inside(page, '[data-testid="restore-blocked"]', width, label(`${where}原因`));
        await noPageScroll(page, label(where));
      };
      if (width > 390) {
        await page.goto('/admin/staff');
        await expect(page.locator('.staff-table tbody tr.ant-table-row')).toHaveCount(STAFF.length + 1);
        await check('列表行');
        const box = page.locator('.staff-table .ant-table-content, .staff-table .ant-table-body').first();
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`员工表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
      }
      await page.goto('/admin/staff/7');
      await check('详情页');
      if (width === 390) console.log(`页头高 ${label('员工详情')}：${await expectPinnedHeadShort(page, label('员工详情页头贴顶'))}`); // crm-sticky-tabs#2 🟡4
      await ctx.close();
    });
  }
}

// PR #13 测试审查 🟢1 + Amos 12-10 同意显示字数：原因框按"字"（码点）数，和后端 Reasons 一样。
// 真浏览器里粘 600 个 😀：框里留 500 个（浏览器的 maxlength 按 UTF-16 单元算，只会留 250 个）、发出去 500 个；
// 框下面显示"500 / 500"，计数在弹窗里、在屏幕内，不压到下面的"二次确认"勾选框（手机 390、宽屏 1440）。
// 对着没修的构建跑过、会失败（PR 里写了结果）：还用 maxLength → 只留 250 个、没有计数。
for (const width of [390, 1440]) {
  test(`原因框按字数、显示"n / 500" ${width} 宽：粘 600 个 😀 留 500 个、发出去 500 个，计数不压到勾选框（PR #13 测试审查 🟢1）`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width, height: 844 } });
    const page = await ctx.newPage();
    let sent = '';
    await page.route('**/api/admin/staff/1/disable', async (r) => {
      sent = (r.request().postDataJSON() as { reason: string }).reason;
      await r.fulfill({ json: { ok: true } });
    });
    await page.addInitScript(() => localStorage.setItem('crm-admin-lang', 'zh-CN'));
    await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
    // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
    await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
    await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
    // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
    await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
    await page.route('**/api/admin/staff', (r) => r.fulfill({ json: STAFF }));
    await page.route('**/api/admin/roles', (r) => r.fulfill({ json: ROLES }));
    await page.route('**/api/admin/staff/1', (r) => r.fulfill({ json: STAFF[0] }));
    await page.goto('/admin/staff/1');
    await page.getByRole('button', { name: /禁\s*用/ }).click();
    // 等弹窗的放大动画放完再量坐标（第 2 批后台客户页面 PR CI 偶发红：动画中量到的勾选框在缩放后的位置，上沿 141 < 计数下沿 303）
    const dialog = await shownDialog(page);
    const box = dialog.getByRole('textbox', { name: '原因（必填，写进审计）' });
    const count = dialog.locator('.ant-input-data-count');
    await expect(count).toHaveText('0 / 500');
    await box.fill('😀'.repeat(600));
    const v = await box.inputValue();
    expect([...v].length, `${width}：原因框应该留 500 个字（按码点）`).toBe(500);
    await expect(count).toHaveText('500 / 500');
    const c = (await count.boundingBox())!;
    const k = (await dialog.getByRole('checkbox').boundingBox())!;
    expect(c.x + c.width, `${width}：计数右边出界`).toBeLessThanOrEqual(width);
    expect(c.y + c.height, `${width}：计数（下沿 ${Math.round(c.y + c.height)}）压到了勾选框（上沿 ${Math.round(k.y)}）`).toBeLessThanOrEqual(k.y);
    await noPageScroll(page, `${width} / 原因框`);
    await dialog.getByRole('checkbox').check();
    await dialog.getByRole('button', { name: /禁\s*用/ }).click();
    await expect(dialog).toBeHidden();
    expect([...sent].length, `${width}：发出去的应该是 500 个字`).toBe(500);
    expect(sent).toBe('😀'.repeat(500));
    await ctx.close();
  });
}

/** sel 整个在 box 里，自己的内容也不溢出（scrollWidth 不超过 clientWidth）：没空格的长英文名不断行时会撑出去 */
async function within(page: Page, sel: string, box: string | Locator, label: string) {
  // box 是选择器（往上找最近的祖先）或 Locator（弹窗用 shownDialog 返回的那个，不在字符串里写弹窗选择器）
  const boxEl = typeof box === 'string' ? null : await box.elementHandle();
  const boxName = typeof box === 'string' ? box : '弹窗';
  const r = await page.locator(sel).first().evaluate(
    (el, { b, be }) => {
      const o = el.getBoundingClientRect();
      const c = ((be as Element | null) ?? el.closest(b!)!).getBoundingClientRect();
      return { l: o.left - c.left, r: c.right - o.right, sw: el.scrollWidth, cw: el.clientWidth };
    },
    { b: typeof box === 'string' ? box : null, be: boxEl },
  );
  expect(r.l, `${label}：左边出了 ${boxName}`).toBeGreaterThanOrEqual(0);
  expect(r.r, `${label}：右边出了 ${boxName}`).toBeGreaterThanOrEqual(-0.5);
  expect(r.sw, `${label}：内容宽 ${r.sw} 超过自己 ${r.cw}（溢出）`).toBeLessThanOrEqual(r.cw);
}

// Amos 12-10 默认③：带 ★ 的角色只有超管能分。不是超管的"人事"看到的三处新内容在真浏览器里量（手机 390、宽屏 1440，中英文）：
// ① 已禁用员工的角色带 ★："恢复"灰掉、下面写原因，原因整段在屏幕内；② 改角色下拉里带 ★ 的选项灰掉、后面写"★ 只有超管能分"，选项在屏幕内；
// ③ 编辑带 ★ 的角色：数据范围灰掉、下面写原因，在屏幕内；三处整页都不横滑。
// 对着没修的构建跑过、会失败（PR 里写了结果）：没有灰按钮和原因 → 找不到 restore-blocked；选项没灰；数据范围没灰、找不到 scope-locked。
const HR = { staffId: 70, name: '刘洁', superAdmin: false, testAdmin: false, perms: ['XT-01'] };
const STAR_NAME = 'RiskAndFundsOperationsLeadAPAC';
const STAR_BLOCKED = staff(8, 'DISABLED', { roleName: STAR_NAME, canRestore: false, restoreBlocked: 'HIGH_RISK_ROLE' });
// PR #14 产品审查 🟡3：他现在的角色带 ★（长英文名、没空格）→ 改角色弹窗里多一行提示
const CHANGEABLE = staff(2, 'ACTIVE', { canChangeRole: true, roleName: STAR_NAME, fromStarRole: true });
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1440]) {
    test(`带 ★ 的角色只有超管能分 ${width} 宽（${lang}）：恢复灰掉写原因、改角色选项灰掉、数据范围灰掉写原因，都在屏幕内、不横滑（Amos 12-10 默认③）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 844 } });
      const page = await ctx.newPage();
      const zh = lang === 'zh-CN';
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
      await page.route('**/api/admin/me', (r) => r.fulfill({ json: HR }));
      // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
      await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
      // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
      await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
      await page.route('**/api/admin/staff', (r) => r.fulfill({ json: [...STAFF, STAR_BLOCKED] }));
      await page.route('**/api/admin/roles', (r) => r.fulfill({ json: ROLES }));
      await page.route('**/api/admin/staff/8', (r) => r.fulfill({ json: STAR_BLOCKED }));
      await page.route('**/api/admin/staff/2', (r) => r.fulfill({ json: CHANGEABLE }));
      await page.route('**/api/admin/staff/roles', (r) =>
        r.fulfill({ json: [{ id: 4, name: '财务', code: 'fn', highRisk: false, assignable: true }, { id: 30, name: STAR_NAME, code: '', highRisk: true, assignable: false }] }));
      await page.route('**/api/admin/roles/permissions', (r) => r.fulfill({ json: GROUPS.map((g) => ({ ...g, perms: g.perms.map((p) => ({ ...p, assignable: !p.highRisk })) })) }));
      await page.route('**/api/admin/roles/20', (r) => r.fulfill({ json: { ...ROLES[2], perms: ['P0-00', 'P2-02'] } }));
      // ① 恢复灰掉
      await page.goto('/admin/staff/8');
      await expect(page.getByTestId('restore-blocked'), label('恢复原因')).toHaveText(zh ? `角色「${STAR_NAME}」带 ★ 权限点：只有超管能恢复` : `Role "${STAR_NAME}" has ★ permissions: only a super admin can restore`);
      await expect(page.locator('button[aria-describedby="restore-blocked-8"]')).toBeDisabled();
      await inside(page, '[data-testid="restore-blocked"]', width, label('恢复原因'));
      await noPageScroll(page, label('详情页'));
      // ② 改角色下拉
      await page.goto('/admin/staff/2');
      await page.getByRole('button', { name: zh ? /改\s*角\s*色/ : 'Change role' }).click();
      const dialog = await shownDialog(page);
      await dialog.getByRole('combobox').click();
      const dropdown = await shownSelectDropdown(page);
      const opt = dropdownOption(dropdown, STAR_NAME);
      await expect(opt, label('带 ★ 的选项应该灰掉')).toHaveClass(/ant-select-item-option-disabled/);
      // PR #14 产品审查 🟡2：括号在翻译里——中文全角、英文半角
      await expect(opt).toHaveText(zh ? `${STAR_NAME}（★ 只有超管能分）` : `${STAR_NAME} (★ super admin only)`);
      await inside(page, dropdown, width, label('下拉'));
      await page.keyboard.press('Escape');
      // PR #14 产品审查 🟡3：提示整行在弹窗里、不溢出（角色名是没空格的长英文）
      await expect(dialog.getByTestId('from-star-role'), label('改走提示')).toHaveText(
        zh ? `他现在的角色「${STAR_NAME}」带 ★ 权限点：改走后只有超管能改回来。` : `Their current role "${STAR_NAME}" has ★ permissions: once changed, only a super admin can change it back.`,
      );
      await within(page, '[data-testid="from-star-role"]', dialog, label('改走提示'));
      await inside(page, '[data-testid="from-star-role"]', width, label('改走提示'));
      await noPageScroll(page, label('改角色弹窗'));
      // ③ 编辑带 ★ 的角色：数据范围灰掉
      await page.goto('/admin/staff/roles/20');
      await expect(page.getByTestId('scope-locked'), label('数据范围原因')).toHaveText(zh ? '这个角色带 ★ 权限点：数据范围只有超管能改。' : 'This role has ★ permissions: only a super admin can change its data scope.');
      await expect(page.locator('.role-form .ant-select').first()).toHaveClass(/ant-select-disabled/);
      await inside(page, '[data-testid="scope-locked"]', width, label('数据范围原因'));
      await noPageScroll(page, label('编辑角色页'));
      await ctx.close();
    });
  }
}

// Amos 12-10 默认②：邀请已作废的详情不再写"请联系 Amos"，改成"要用请用同一邮箱新建员工"
test('邀请已作废的详情：写"要用请用同一邮箱新建员工"，不再叫人联系 Amos（Amos 12-10 默认②）', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
  const page = await ctx.newPage();
  const voided = { ...STAFF[4], voided: { at: '2026-12-10 09:30', by: 'Amos', reason: '首位超管激活时自动作废' } };
  await open(page, 'zh-CN', '/staff/5');
  await page.route('**/api/admin/staff/5', (r) => r.fulfill({ json: voided }));
  await page.reload();
  await expect(page.getByTestId('voided')).toContainText('要用请用同一邮箱新建员工');
  await expect(page.getByTestId('voided')).not.toContainText('联系 Amos');
  await inside(page, '[data-testid="voided"]', 390, '作废说明');
  await noPageScroll(page, '作废详情');
  await ctx.close();
});

// PR #14 产品审查 🟡1：作废记录的邮箱已用于新建员工 → 详情写"这个邮箱已用于新建员工「名字」（#号）"、链到新记录；名字是没空格的长英文，
// 手机 390、宽屏 1440，中英文：链接在说明框里、不溢出、整页不横滑；点了到新记录的详情。对着没修的构建跑过、会失败（找不到 reused-by）。
const REUSED_NAME = 'NewlyInvitedStaffMemberWithAVeryLongName';
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [390, 1440]) {
    test(`邀请已作废、邮箱已用于新建员工 ${width} 宽（${lang}）：写是谁并链过去，在屏幕内、不溢出（PR #14 产品审查 🟡1）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 844 } });
      const page = await ctx.newPage();
      const zh = lang === 'zh-CN';
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      const voided = { ...STAFF[4], voided: { at: '2026-12-10 09:30', by: 'Amos', reason: '首位超管激活时自动作废' }, reusedBy: { id: 7, name: REUSED_NAME } };
      await page.route('**/api/admin/staff/5', (r) => r.fulfill({ json: voided }));
      await page.route('**/api/admin/staff/7', (r) => r.fulfill({ json: staff(7, 'INVITED', { name: REUSED_NAME }) }));
      await open(page, lang, '/staff/5');
      const link = page.getByTestId('reused-by');
      await expect(link, label('链接')).toHaveText(zh ? `这个邮箱已用于新建员工「${REUSED_NAME}」（#7）` : `This email has been used for a new staff member: ${REUSED_NAME} (#7).`);
      await expect(page.getByTestId('voided')).not.toContainText(zh ? '要用请用同一邮箱新建员工' : 'To use this email');
      await within(page, '[data-testid="reused-by"]', '[data-testid="voided"]', label('链接'));
      await inside(page, '[data-testid="voided"]', width, label('作废说明'));
      await noPageScroll(page, label('作废详情'));
      await link.click();
      await expect(page).toHaveURL(/\/admin\/staff\/7$/);
      await expect(page.locator('h1')).toContainText(REUSED_NAME);
      await expect(page.getByTestId('voided')).toHaveCount(0);
      await ctx.close();
    });
  }
}

// D4-3 第 2 轮（🟡2、🟢1）：员工列表的状态标签（在职 / 已邀请 / 已禁用 / 2FA 已重置）、角色列表的标签和主按钮，亮色暗色都 ≥ 4.5:1。
// 对着没修的构建跑过：亮色"在职"绿 3.37、"已邀请"金 2.76、"2FA 已重置"橙 3.34 都会失败。
for (const theme of ['light', 'dark'] as const) {
  test(`员工与角色的文字对比度（${theme}）：状态标签、主按钮 ≥ 4.5:1`, async ({ browser }) => {
    const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
    const page = await ctx.newPage();
    await open(page, 'zh-CN', '/staff', theme);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(page.locator('.staff-table .ant-tag').first()).toBeVisible();
    await expectGoodContrast(page, `${theme} / 员工列表`);
    await page.goto('/admin/staff/roles');
    await expect(page.locator('.role-table tbody tr.ant-table-row')).toHaveCount(ROLES.length);
    await expectGoodContrast(page, `${theme} / 角色列表`);
    await ctx.close();
  });
}
