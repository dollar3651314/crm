import { chooseOption, expect, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { expectNoLayoutProblems } from '../support/layout';

// 员工列表在手机宽度（390）的实际排版（PR #11 产品复审 🟡1）：以前只断言了标签的 CSS 属性（white-space、max-width），
// 真浏览器里表格内容宽 383～397px、可见 366px，"角色"一栏被挤出屏幕。这里在真浏览器里量排版：
// 表格不横滑（scrollWidth ≤ clientWidth）、四列表头和每行的角色名都在可见范围内，中文、英文界面 × 短、长角色名 × 长短姓名（含没空格的长英文名）都核对。
// 第 1 批 D4-2（PR #27 联合审查 🟡1）：≤ 860 宽改成每人一张卡片（LB-13；4 列小号表格的表头、状态、2FA 会被逐字折断）。
// 同样的数据组合，改量：没有表格；卡片列表不横滑；每张卡片和卡片里每一行（姓名 + 状态、2FA、角色、数据范围）都在屏幕内；每张卡片的角色行就是这个角色名；
// 另加通用排版检查（词不拆两行）。
// 页面、样式、Nginx 都是真的；只把"我是谁"和员工列表两个接口换成固定数据（要凑出长角色名和三种 2FA 状态，真库里没有这些数据）。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08', 'XT-09'] };
const ROLES = ['财务', '客户服务主管（亚太区夜班）', 'Customer service supervisor'];
/** 卡片上显示的角色名：预置角色（角色码 fn、原名"财务"）英文界面写英文（#266 crm-regression-fix-b#1 第 17 项，config/roleName.ts）；改过名的照原名 */
const shownRole = (role: string, lang: string) => (lang === 'en' && role === '财务' ? 'Finance' : role);
// 没空格的长英文姓名：浏览器不会自然断行，只有 shell.css 窄屏的 word-break / overflow-wrap 能让它不撑宽表格。
// 少了它，删掉那段 CSS 测试照样通过（PR #11 测试复审 🟡1：排版修复的 e2e 数据没触发修复条件）。
const NAMES = ['F9', '王小明明明明', 'Konstantinopolskaya-Wahlberg'];

function rows(role: string, name: string) {
  const row = (id: number, extra: object) => ({
    id, name, email: `staff${id}@example.test`, roleId: 4, roleName: role, roleCode: 'fn', status: 'ACTIVE', has2fa: true,
    resetPending: false, resetExpired: false, lastLoginAt: '2026-12-09 10:00', createdAt: '2026-12-01 09:00', ...extra,
  });
  return [
    row(9, {}),
    row(10, { has2fa: false, resetPending: true }),
    row(11, { has2fa: false, resetExpired: true }),
    row(12, { status: 'INVITED', has2fa: false }),
  ];
}

async function open(page: Page, lang: 'zh-CN' | 'en', role: string, name: string) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  // 第 1 批 D3a 起外壳的铃铛人人都取未读数：固定数据页面也要接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/staff', (r) => r.fulfill({ json: rows(role, name) }));
  // 第 1 批 D1 起列表页还取角色数（标签页上的数字）：也给固定数据，不然真后端回 401 会把页面带去登录页
  await page.route('**/api/admin/roles', (r) => r.fulfill({ json: [] }));
  await page.goto('/admin/staff');
  await expect(page.getByTestId('staff-card')).toHaveCount(4);
}

for (const lang of ['zh-CN', 'en'] as const) {
  test(`手机宽度 390 的员工列表（${lang}）：每人一张卡片、不横滑，姓名、状态、2FA、角色、数据范围和每张卡片的角色名都在屏幕内（短、长角色名，长短姓名、没空格的长英文姓名；PR #11 产品复审 🟡1）`, async ({ browser }) => {
    for (const role of ROLES) {
      for (const name of NAMES) {
        const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
        const page = await ctx.newPage();
        await open(page, lang, role, name);
        const label = `${lang} / ${role} / ${name}`;
        // 没有表格；卡片列表的内容宽不超过可见宽
        await expect(page.locator('.ant-table-wrapper')).toHaveCount(0);
        const box = page.getByTestId('staff-cards');
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, `${label}：卡片列表内容宽 ${sw} 超过可见宽 ${cw}`).toBeLessThanOrEqual(cw);
        // 整页也不横滑
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), label).toBe(true);
        // 每张卡片、卡片里每一行完整落在视口里（以前量四列表头）
        const parts = page.locator('[data-testid=staff-card], [data-testid=staff-card] > *');
        await expect(parts).toHaveCount(4 * 5);
        for (let i = 0; i < 20; i++) {
          const b = (await parts.nth(i).boundingBox())!;
          expect(b.x, `${label}：卡片第 ${i + 1} 块左边出界`).toBeGreaterThanOrEqual(0);
          expect(b.x + b.width, `${label}：卡片第 ${i + 1} 块右边出界`).toBeLessThanOrEqual(390);
        }
        const roleLines = page.getByTestId('staff-card-role');
        await expect(roleLines).toHaveCount(4);
        for (let i = 0; i < 4; i++) {
          await expect(roleLines.nth(i)).toHaveText(new RegExp(`${shownRole(role, lang).replace(/[()（）]/g, '\\$&')}$`));
          const b = (await roleLines.nth(i).boundingBox())!;
          expect(b.x + b.width, `${label}：第 ${i + 1} 张卡片的角色名右边出界`).toBeLessThanOrEqual(390);
        }
        await expectNoLayoutProblems(page, label);
        await ctx.close();
      }
    }
  });
}

// 第 6 批 B6-9f（AC-35-06 L11）：员工加时间下拉，默认"全部（不限时间）"（LB-2 例外，Amos 12-22 确认）。
// 390 / 1280 × 中英文：下拉、数据范围筛选都在屏内；默认首次请求不带时间参数；选"近 30 天"发 span=30d，没人时"没有符合筛选条件的结果"和"清除筛选"在屏内；
// 选"自定义"出现的日期范围也在屏内；新加的部分不横滑（空状态时整页 + 通用排版检查，自定义后量筛选条）
for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [1280, 390]) {
    test(`L11 员工 ${width} 宽（${lang}）：时间下拉默认"全部"、首次请求不带时间参数；近 30 天没人时空状态在屏内；自定义的日期范围在屏内（B6-9f）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `L11 / ${lang} / ${width} / ${p}`;
      const urls: string[] = [];
      await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
      await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
      await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
      await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
      await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
      await page.route('**/api/admin/roles', (r) => r.fulfill({ json: [] }));
      await page.route((u) => u.pathname === '/api/admin/staff', (r) => {
        urls.push(r.request().url());
        return r.fulfill({ json: new URL(r.request().url()).searchParams.has('span') ? [] : rows(ROLES[1], NAMES[2]) });
      });
      await page.goto('/admin/staff');
      const span = page.getByTestId('span');
      await expect(span).toHaveCount(1);
      await expect(span).toContainText(lang === 'en' ? 'All (any time)' : '全部（不限时间）');
      expect(new URL(urls[0]).search, label('首次请求')).toBe('');
      const inside = async (sel: string, what: string) => {
        const l = page.locator(sel);
        await expect(l.first()).toBeVisible();
        const b = (await l.first().boundingBox())!;
        expect(b.x, label(`${what}左边出界`)).toBeGreaterThanOrEqual(0);
        expect(b.x + b.width, label(`${what}右边出界（${Math.round(b.x + b.width)} > ${width}）`)).toBeLessThanOrEqual(width + 0.5);
      };
      await inside('[data-testid=span]', '时间下拉');
      await inside('[data-testid=scope-filter]', '数据范围筛选');
      const opt = async (title: string) => (await shownSelectDropdown(page)).getByTitle(title, { exact: true });
      await span.click();
      await chooseOption(await opt(lang === 'en' ? 'Last 30 days' : '近 30 天'));
      await expect(page.getByTestId('empty-filtered')).toHaveCount(1);
      expect(urls.some((u) => new URL(u).searchParams.get('span') === '30d'), label('近 30 天发 span=30d')).toBe(true);
      await inside('[data-testid=empty-filtered]', '空状态');
      await inside('[data-testid=clear-filters]', '清除筛选');
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), label('整页不横滑')).toBe(true);
      await expectNoLayoutProblems(page, label('排版'));
      await span.click();
      await chooseOption(await opt(lang === 'en' ? 'Custom' : '自定义'));
      await expect(page.locator('.ant-picker-range')).toHaveCount(1);
      await inside('.ant-picker-range', '日期范围');
      // 只量新加的筛选条：选"自定义"没填日期按"全部"取回长姓名、长角色的行，1280 宽表格本身横出 26px 是老问题（记待统一修复，B6-9f 发现）
      await inside('.filters', '筛选条');
      const [fsw, fcw] = await page.locator('.filters').evaluate((el) => [el.scrollWidth, el.clientWidth]);
      expect(fsw, label(`自定义后筛选条内容宽 ${fsw} 超过可见宽 ${fcw}`)).toBeLessThanOrEqual(fcw);
      await expectNoLayoutProblems(page, label('自定义后筛选条排版'), { scope: '.filters' });
      await ctx.close();
    });
  }
}
