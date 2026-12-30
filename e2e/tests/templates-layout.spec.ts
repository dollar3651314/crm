import { expectPinnedHeadShort } from '../support/layout';
import { expect, test, type Page } from '../support/fixtures';

// 设置 › 通知模板（第 1 批 D3b）在手机 390 和宽屏 1440、中文和英文下的实际排版：页面、样式、Nginx 是真的；接口换成固定数据
// （要凑出长英文主题、长变量名、有问题的字段，真库里一次凑不齐）。核对：整页不横滑；宽屏列表是表格、390 宽每个模板一张卡片；
// 编辑页的标签、字段、变量块、预览、保存条都在屏幕内；预览里的长英文换行不撑宽。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-06', 'XT-08'] };
const LONG_EN = 'CustomerAccountWithdrawalVerificationNumber51002993WithoutSpaces';
const KEYS: [string, string, string, 'STAFF' | 'SECURITY'][] = [
  ['STAFF_INVITE', '员工邀请', 'Staff invitation', 'STAFF'],
  ['STAFF_CODE', '登录验证码', 'Sign-in code', 'STAFF'],
  ['E49_REBOUND', '2FA 重新绑定', '2FA re-bound', 'STAFF'],
  ['E49_RESET', '2FA 被重置', '2FA reset', 'STAFF'],
  ['E49_ALERT', '重置 2FA 提醒', '2FA reset alert', 'SECURITY'],
  ['STAFF_NEW', '新增员工提醒', 'New staff alert', 'SECURITY'],
  ['STAFF_NEW_INIT', '初始超管提醒', 'Initial super admin alert', 'SECURITY'],
  ['STAFF_ROLE', '改角色提醒', 'Role change alert', 'SECURITY'],
  ['ROLE_PERMS', '改权限提醒', 'Permission change alert', 'SECURITY'],
  ['CERT_EXPIRY', '证书到期提醒', 'Certificate expiry alert', 'SECURITY'],
];
const LIST = {
  items: KEYS.map(([key, nameZh, nameEn, audience], i) => ({
    key,
    nameZh,
    nameEn,
    audience,
    // 发给安全提醒邮箱的只读（PR #19 运维安全审查 🟡2）：窄屏上"只读 + 理由"也不能挤破卡片
    editable: audience === 'STAFF',
    version: i === 3 ? 4 : 1,
    changed: i === 3,
    updatedAt: i === 3 ? '2026-12-10T09:30:00' : null,
    updatedBy: i === 3 ? 'Customer Service Supervisor K2' : null,
    zhSubject: i === 3 ? `你的 2FA 已被重置 ${LONG_EN}` : `【安全提醒】${nameZh}`,
    enSubject: i === 3 ? `Your 2FA has been reset ${LONG_EN}` : nameEn,
  })),
};
const DETAIL = {
  ...LIST.items[0],
  version: 3,
  zh: { subject: '邀请你加入 crm 内部后台', body: `{name} 你好：\n\n你被邀请为 {role}，请在 {deadline} 前打开下面的链接设置密码：\n{link}\n\n${LONG_EN}` },
  en: { subject: 'You are invited to the crm admin console', body: `Hello {name},\n\nYou have been invited as {role}. Open the link below before {deadline}:\n{link}\n\n${LONG_EN}` },
  // 员工模板正文下面的固定结尾（灰着、改不了；邀请信的那一句，PR #19 复审 🟡4）
  fixedTail: { zh: '没想加入或不认识邀请你的人，不要打开链接，删掉这封信即可。', en: 'Not expecting this invitation? Do not open the link; just delete this email.' },
  required: ['deadline', 'link'],
  optional: ['name', 'role'],
  samples: { name: ['张三', 'Zhang San'], role: ['客服', 'Customer service'], deadline: ['2026-12-12 09:00', '2026-12-12 09:00'], link: ['https://crm.example.test/admin/invite?t=…', 'https://crm.example.test/admin/invite?t=…'] },
  subjectMax: 200,
  bodyMax: 4000,
  updatedAt: '2026-12-10T09:30:00',
  updatedBy: 'Customer Service Supervisor K2',
};
const PREVIEW = {
  subject: `邀请你加入 crm 内部后台 / You are invited to the crm admin console`,
  body: `张三 你好：\n\n你被邀请为 客服，请在 2026-12-12 09:00 前打开下面的链接设置密码：\nhttps://crm.example.test/admin/invite?t=${LONG_EN}\n\n${LONG_EN}\n\nHello Zhang San, …`,
};

async function openMocked(page: Page, lang: 'zh-CN' | 'en', path: string, bad = false) {
  await page.addInitScript((l) => localStorage.setItem('crm-admin-lang', l), lang);
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 第 1 批 D4-b 起外壳人人都取首页待办数（菜单角标）：固定数据页面也接住，不然真后端回 401 把页面带去登录页
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route((u) => u.pathname === '/api/admin/mail-templates', (r) => r.fulfill({ json: LIST }));
  await page.route((u) => u.pathname === '/api/admin/mail-templates/STAFF_INVITE', (r) => r.fulfill({ json: DETAIL }));
  await page.route('**/api/admin/mail-templates/STAFF_INVITE/preview', (r) =>
    bad
      ? r.fulfill({ status: 400, json: { code: 'TEMPLATE_INVALID', message: '模板有问题', fields: { 'zh.body': { code: 'LINK', detail: 'www.example.com' } } } })
      : r.fulfill({ json: PREVIEW }),
  );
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
    test(`通知模板列表排版 ${width} 宽（${lang}）：宽屏表格、390 宽卡片，不横滑（第 1 批 D3b）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await openMocked(page, lang, '/settings/templates');
      if (width === 390) {
        await expect(page.locator('.tpl-card')).toHaveCount(10);
        await inside(page, '.tpl-card', width, label('卡片'));
        await inside(page, '.tpl-card > *', width, label('卡片里的行'));
        await inside(page, '.tpl-locked', width, label('只读标签和理由'));
      } else {
        await expect(page.locator('.tbl-wrap tbody tr.ant-table-row')).toHaveCount(10);
        await inside(page, '.tbl-wrap', width, label('表格容器'));
        await expect(page.locator('.tpl-locked')).toHaveCount(6);
        const box = page.locator('.tbl-wrap .ant-table-content').first();
        const [sw, cw] = await box.evaluate((el) => [el.scrollWidth, el.clientWidth]);
        expect(sw, label(`表格内容宽 ${sw} 超过可见宽 ${cw}`)).toBeLessThanOrEqual(cw);
      }
      await inside(page, '.tabs > *', width, label('设置标签'));
      await noPageScroll(page, label('通知模板列表'));
      await ctx.close();
    });

    test(`通知模板编辑页排版 ${width} 宽（${lang}）：字段、变量、预览、保存条在屏幕内；有问题时就近显示（第 1 批 D3b）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await openMocked(page, lang, '/settings/templates/STAFF_INVITE');
      await expect(page.getByTestId('preview-body')).toContainText(LONG_EN);
      for (const sel of ['.tabs > *', '.tpl-form .field', '.tpl-var', '.tpl-var-sample', '[data-testid=history]', '.tpl-preview', '[data-testid=preview-body]', '[data-testid=tpl-actions]', '[data-testid=tpl-tail]']) {
        await inside(page, sel, width, label(sel));
      }
      await noPageScroll(page, label('编辑页'));
      if (width === 390) console.log(`页头高 ${label('模板编辑')}：${await expectPinnedHeadShort(page, label('模板编辑页头贴顶'))}`); // crm-sticky-tabs#2 🟡4
      await ctx.close();

      // 有问题：字段下面的提示、标签红点、预览挡住，也都在屏幕内
      const c2 = await browser.newContext({ viewport: { width, height: 900 } });
      const p2 = await c2.newPage();
      await openMocked(p2, lang, '/settings/templates/STAFF_INVITE', true);
      await expect(p2.getByTestId('err-zh.body')).toBeVisible();
      await expect(p2.getByTestId('preview-blocked')).toBeVisible();
      await inside(p2, '[data-testid="err-zh.body"]', width, label('字段问题'));
      await inside(p2, '.tab-dot', width, label('红点'));
      await noPageScroll(p2, label('编辑页（有问题）'));
      await c2.close();
    });
  }
}
