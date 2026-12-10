import { expect, test, type Page } from '../support/fixtures';

// 员工列表在手机宽度（390）的实际排版（PR #11 产品复审 🟡1）：以前只断言了标签的 CSS 属性（white-space、max-width），
// 真浏览器里表格内容宽 383～397px、可见 366px，"角色"一栏被挤出屏幕。这里在真浏览器里量排版：
// 表格不横滑（scrollWidth ≤ clientWidth）、四列表头和每行的角色名都在可见范围内，中文、英文界面 × 短、长角色名 × 长短姓名（含没空格的长英文名）都核对。
// 页面、样式、Nginx 都是真的；只把"我是谁"和员工列表两个接口换成固定数据（要凑出长角色名和三种 2FA 状态，真库里没有这些数据）。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-08', 'XT-09'] };
const ROLES = ['财务', '客户服务主管（亚太区夜班）', 'Customer service supervisor'];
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
  await page.route('**/api/admin/staff', (r) => r.fulfill({ json: rows(role, name) }));
  // 第 1 批 D1 起列表页还取角色数（标签页上的数字）：也给固定数据，不然真后端回 401 会把页面带去登录页
  await page.route('**/api/admin/roles', (r) => r.fulfill({ json: [] }));
  await page.goto('/admin/staff');
  await expect(page.locator('.ant-table-wrapper tbody tr.ant-table-row')).toHaveCount(4);
}

for (const lang of ['zh-CN', 'en'] as const) {
  test(`手机宽度 390 的员工列表（${lang}）：表格不横滑，姓名、状态、2FA、角色四列和每行的角色名都在屏幕内（短、长角色名，长短姓名、没空格的长英文姓名；PR #11 产品复审 🟡1）`, async ({ browser }) => {
    for (const role of ROLES) {
      for (const name of NAMES) {
        const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
        const page = await ctx.newPage();
        await open(page, lang, role, name);
        const label = `${lang} / ${role} / ${name}`;
        // 表格的滚动容器：内容宽不超过可见宽
        const box = page.locator('.ant-table-wrapper .ant-table-content, .ant-table-wrapper .ant-table-body').first();
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, `${label}：表格内容宽 ${sw} 超过可见宽 ${cw}`).toBeLessThanOrEqual(cw);
        // 整页也不横滑
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), label).toBe(true);
        // 四列表头和每行的角色单元格完整落在视口里
        const heads = page.locator('.ant-table-wrapper thead th');
        await expect(heads).toHaveCount(4);
        for (let i = 0; i < 4; i++) {
          const b = (await heads.nth(i).boundingBox())!;
          expect(b.x, `${label}：第 ${i + 1} 列表头左边出界`).toBeGreaterThanOrEqual(0);
          expect(b.x + b.width, `${label}：第 ${i + 1} 列表头右边出界`).toBeLessThanOrEqual(390);
        }
        const roleCells = page.locator('.ant-table-wrapper tbody tr.ant-table-row td:nth-child(4)');
        await expect(roleCells).toHaveCount(4);
        for (let i = 0; i < 4; i++) {
          await expect(roleCells.nth(i)).toHaveText(role);
          const b = (await roleCells.nth(i).boundingBox())!;
          expect(b.x + b.width, `${label}：第 ${i + 1} 行的角色名右边出界`).toBeLessThanOrEqual(390);
        }
        await ctx.close();
      }
    }
  });
}
