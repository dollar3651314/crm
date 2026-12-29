import { expect, test, type Page } from '../support/fixtures';
import { expectGoodContrast } from '../support/contrast';
import { expectNoLayoutProblems } from '../support/layout';

// 首页待办 + 经营看板（第 1 批 D4-b 框架，crm-proto-gap#1 接上日报和近 7 天图）、设置 › 提醒邮箱（D4-c）在真浏览器里的排版：1440 / 1280 / 390 宽 × 中英文。
// 页面、样式、Nginx 都是真的；接口换成固定数据（要凑出长标题、已超时 / 24 小时内 / 没有截止三种颜色、长邮箱、三种测试邮件状态，真库里没有这些数据）。
// 每个组合都查：整页不横滑；hero 的大按钮、其余待办的每一行、看板 4 张卡、提醒邮箱每一类和输入框都在屏幕内；通用排版检查（support/layout.ts）。
// 截图另存（D4-3 交付），不在这里。

const SA = { staffId: 1, name: 'SA1', superAdmin: true, testAdmin: false, perms: ['XT-01', 'XT-04', 'XT-06', 'XT-08', 'XT-09', 'SP-01', 'ZJ-02'] };
const NOW = '2026-12-10 10:00:00';
const LONG_NAME = 'Konstantinopolskaya-Wahlberg';

const TODOS = {
  now: NOW,
  items: [
    { source: 'APPROVAL', titleZh: '待领取审批单 12 张', titleEn: '12 approvals waiting to be claimed', dueAt: '2026-12-10 09:40:00', overdue: true, link: '/approvals', actionZh: '去审批中心领取', actionEn: 'Go to approvals' },
    { source: 'TWO_FACTOR', titleZh: `员工"${LONG_NAME}"还没绑 2FA`, titleEn: `Staff "${LONG_NAME}" has not set up 2FA yet`, dueAt: '2026-12-10 15:00:00', overdue: false, link: '/staff/9', actionZh: '去员工与角色', actionEn: 'Go to staff' },
    { source: 'TWO_FACTOR', titleZh: '员工"王小明明明明"还没绑 2FA', titleEn: 'Staff "王小明明明明" has not set up 2FA yet', dueAt: '2026-12-13 10:00:00', overdue: false, link: '/staff/10', actionZh: '去员工与角色', actionEn: 'Go to staff' },
    // 和后端一致（D4-3 第 2 轮 🟢6）：AlertRecipientTodoSource 不给截止时间，HomeTodoService 按截止排、没有截止的排最后
    { source: 'ALERT', titleZh: '提醒邮箱有 4 类没填，这类提醒发不出去', titleEn: '4 alert categories have no recipient; those alerts cannot be sent', dueAt: null, overdue: false, link: '/settings/alert-recipients', actionZh: '去填提醒邮箱', actionEn: 'Add alert recipients' },
  ],
};
// 审批角标和待办里"待领取审批单 12 张"同一个数；空首页时两边都是 0
const APPROVALS_BADGE = { n: 12, mine: 12 };
const NO_APPROVALS = { n: 0, mine: 0 };
// crm-proto-gap#1 第 3 项起看板接上日报：凑最长的数（千万级金额、负的净入金、四位数注册）和 7 天折线图
const DASH = {
  ready: true,
  snapshotAt: '14:30:05',
  cards: [
    { key: 'deposit', titleZh: '今天入金', titleEn: 'Deposits today', value: '12345678.90', sum7: '98765432.10' },
    { key: 'withdrawal', titleZh: '今天出金', titleEn: 'Withdrawals today', value: '23456789.01', sum7: '87654321.09' },
    { key: 'netDeposit', titleZh: '今天净入金', titleEn: 'Net deposits today', value: '-11111110.11', sum7: '11111111.01' },
    { key: 'registrations', titleZh: '今天新注册', titleEn: 'New registrations today', value: '1234', sum7: '8765', kyc7: '4321' },
  ],
  days: ['2026-12-04', '2026-12-05', '2026-12-06', '2026-12-07', '2026-12-08', '2026-12-09', '2026-12-10'].map((d, i) => ({
    serverDay: d,
    deposit: String(1000 * (i + 1) * (i + 1)),
    withdrawal: String(500 * (7 - i)),
    netDeposit: String(1000 * (i + 1) * (i + 1) - 500 * (7 - i)),
  })),
};
const LONG_EMAIL = `${'night-shift-operations'}.${'reconciliation-team'}@finance-department.example.test`;
const ALERTS = {
  categories: [
    { key: 'MT5', nameZh: 'MT5 异常', nameEn: 'MT5 alerts', emails: [
      { id: 1, email: 'ops@example.test', testStatus: 'SENT' },
      { id: 2, email: LONG_EMAIL, testStatus: 'FAILED' },
      { id: 3, email: 'mt5-duty@example.test', testStatus: 'PENDING' },
    ] },
    { key: 'RECON', nameZh: '对账差异', nameEn: 'Reconciliation differences', emails: [{ id: 4, email: 'fin@example.test', testStatus: 'SENT' }] },
    { key: 'UNK', nameZh: '资金单状态不明', nameEn: 'Unclear funding status', emails: [] },
    { key: 'NORULE', nameZh: '未配返佣的成交', nameEn: 'Trades without a rebate rule', emails: [] },
    { key: 'PAYOUT', nameZh: '出金付款异常', nameEn: 'Payout failures', emails: [] },
    { key: 'SIG', nameZh: 'TopUP 回调验签失败', nameEn: 'TopUP callback signature failures', emails: [] },
  ],
  securityEmails: ['security-alert@crm.example.test', 'cto@crm.example.test'],
  emailMax: 254,
};

async function open(page: Page, lang: 'zh-CN' | 'en', path: string, todos: object = TODOS, theme: 'light' | 'dark' = 'light') {
  await page.addInitScript(
    ([l, th]) => {
      localStorage.setItem('crm-admin-lang', l);
      localStorage.setItem('crm-admin-theme', th);
    },
    [lang, theme],
  );
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: SA }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: todos === TODOS ? APPROVALS_BADGE : NO_APPROVALS }));
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: todos }));
  await page.route('**/api/admin/home/dashboard', (r) => r.fulfill({ json: DASH }));
  // 测试邮件"发送中"会每 5 秒重取，固定数据一直是同一份
  await page.route((u) => u.pathname === '/api/admin/alert-recipients', (r) => r.fulfill({ json: ALERTS }));
  await page.goto(`/admin${path}`);
}

async function noPageScroll(page: Page, label: string) {
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `${label}：整页内容宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
}

async function inside(page: Page, sel: string, width: number, label: string, min = 1) {
  const els = page.locator(sel);
  const n = await els.count();
  expect(n, `${label}：${sel} 应至少 ${min} 个，实际 ${n}`).toBeGreaterThanOrEqual(min);
  for (let i = 0; i < n; i++) {
    const b = (await els.nth(i).boundingBox())!;
    expect(b.x, `${label}：${sel} 第 ${i + 1} 个左边出界`).toBeGreaterThanOrEqual(0);
    expect(b.x + b.width, `${label}：${sel} 第 ${i + 1} 个右边出界（${Math.round(b.x + b.width)} > ${width}）`).toBeLessThanOrEqual(width + 0.5);
  }
}

for (const lang of ['zh-CN', 'en'] as const) {
  for (const width of [1440, 1280, 390]) {
    test(`首页待办 + 经营看板排版 ${width} 宽（${lang}）：hero 大按钮、其余待办每行、看板 4 张卡都在屏幕内，不横滑，词不拆行（第 1 批 D4-b）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await open(page, lang, '/home');
      await expect(page.getByTestId('hero-title')).toHaveText(lang === 'en' ? '12 approvals waiting to be claimed' : '待领取审批单 12 张');
      await expect(page.getByTestId('todo-row')).toHaveCount(3);
      await expect(page.locator('[data-testid=home-dash] .kpi')).toHaveCount(4);
      // 菜单角标 = 待办数（390 宽菜单收起，只在宽屏查）
      if (width > 860) await expect(page.getByTestId('home-badge')).toContainText('4');
      // 截止颜色：已超时红、24 小时内橙、更远（还剩 3 天）灰、没有截止灰；没有截止的（提醒邮箱）排最后
      const dues = page.getByTestId('todo-due');
      await expect(dues.nth(0)).toHaveClass(/red/);
      await expect(dues.nth(1)).toHaveClass(/orange/);
      await expect(dues.nth(2)).toHaveClass(/muted/);
      await expect(dues.nth(2)).toHaveText(lang === 'en' ? '3 d left' : '还剩 3 天');
      await expect(dues.nth(3)).toHaveClass(/muted/);
      await expect(dues.nth(3)).toHaveText(lang === 'en' ? 'No deadline' : '没有截止时间');
      await expect(page.getByTestId('todo-row').last()).toContainText(lang === 'en' ? '4 alert categories' : '提醒邮箱有 4 类没填');
      // 灰 = 浏览器里真的是 --muted 的颜色，和红、橙不同
      const colors = await dues.evaluateAll((es) => es.map((e) => getComputedStyle(e).color));
      const muted = await page.evaluate(() => {
        const probe = document.createElement('span');
        probe.style.color = 'var(--muted)';
        document.body.append(probe);
        const c = getComputedStyle(probe).color;
        probe.remove();
        return c;
      });
      expect(colors[2], label('更远的截止是灰色')).toBe(muted);
      expect(colors[3], label('没有截止是灰色')).toBe(muted);
      expect(new Set([colors[0], colors[1], muted]).size, label('红、橙、灰三种颜色不同')).toBe(3);
      await noPageScroll(page, label('首页'));
      await inside(page, '[data-testid=home-hero], .hero-btn', width, label('hero'), 2);
      await inside(page, '[data-testid=todo-row], [data-testid=todo-row] > :not(.todo-break)', width, label('其余待办'), 3 * 3);
      await inside(page, '[data-testid=home-dash] .kpi', width, label('看板卡'), 4);
      // crm-proto-gap#1：近 7 天折线图和它的日期、纵轴刻度都在屏幕内（宽屏 7 个日期标签、手机隔一个显示一个共 4 个，加 6 个刻度）
      await expect(page.getByTestId('dash-chart')).toBeVisible();
      await inside(page, '[data-testid=dash-chart], [data-testid=dash-chart] .xl:visible, [data-testid=dash-chart] .yl', width, label('近 7 天图'), 1 + (width > 520 ? 7 : 4) + 6);
      // 看板在"最该做的事"下面、"其余待办"上面（原型的位置）
      const [hy, dy, ry] = await Promise.all(['home-hero', 'home-dash', 'home-rest'].map(async (id) => (await page.getByTestId(id).boundingBox())!.y));
      expect(hy, label('hero 在看板上面')).toBeLessThan(dy);
      expect(dy, label('看板在其余待办上面')).toBeLessThan(ry);
      await expectNoLayoutProblems(page, label('首页'));
      await ctx.close();
    });

    test(`首页没有待办 ${width} 宽（${lang}）：原型的空状态，不横滑（第 1 批 D4-b）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      await open(page, lang, '/home', { now: NOW, items: [] });
      await expect(page.getByTestId('home-empty')).toContainText(lang === 'en' ? 'Nothing to do right now' : '现在没事要做');
      await expect(page.getByTestId('home-badge')).toHaveCount(0);
      // 审批角标和待办一致：没有待领取的审批单，菜单上也没有审批角标（390 宽菜单收起，只在宽屏查）
      if (width > 860) await expect(page.locator('.mi-badge')).toHaveCount(0);
      await noPageScroll(page, `${lang} / ${width} / 空首页`);
      await expectNoLayoutProblems(page, `${lang} / ${width} / 空首页`);
      await ctx.close();
    });

    test(`设置 › 提醒邮箱排版 ${width} 宽（${lang}）：6 类每类一行，邮箱小块、状态、重发、×、输入框和"添加"都在屏幕内，长邮箱不撑宽，不横滑（第 1 批 D4-c）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      await open(page, lang, '/settings/alert-recipients');
      await expect(page.locator('.ar-row')).toHaveCount(6);
      await expect(page.getByTestId('ar-chip')).toHaveCount(4);
      await expect(page.getByTestId('ar-empty')).toHaveCount(4);
      await expect(page.getByRole('tab', { name: lang === 'en' ? 'Alert emails' : '提醒邮箱' })).toHaveAttribute('aria-selected', 'true');
      await noPageScroll(page, label('提醒邮箱'));
      await inside(page, '.ar-row, .ar-row .ar-name, [data-testid=ar-chip], [data-testid=ar-chip] button, .ar-add input, .ar-add button', width, label('提醒邮箱'), 6);
      // 空着的类一行就够（以前"加一个邮箱"那一块在纵向 flex 里吃了 300px 的 flex-basis，每类一行 330px 高，截图逐张看时发现）
      for (const key of ['UNK', 'NORULE', 'PAYOUT', 'SIG']) {
        const h = (await page.getByTestId(`ar-${key}`).boundingBox())!.height;
        expect(h, label(`${key} 这一行高 ${Math.round(h)}px`)).toBeLessThan(width > 860 ? 80 : 140);
      }
      // 格式错就地显示，提示也在屏幕内、不撑宽
      await page.getByTestId('ar-SIG').locator('input').fill('not-an-email');
      await page.getByTestId('ar-SIG').getByRole('button', { name: lang === 'en' ? 'Add' : '添加' }).click();
      await expect(page.getByTestId('ar-err-SIG')).toHaveText(lang === 'en' ? 'Invalid email address, e.g. name@example.com' : '邮箱格式不对，例：name@example.com');
      await inside(page, '[data-testid=ar-err-SIG]', width, label('错误提示'));
      await noPageScroll(page, label('提醒邮箱 + 错误提示'));
      await expectNoLayoutProblems(page, label('提醒邮箱'));
      await ctx.close();
    });
  }
}

// D4-3 第 2 轮（🟡2、🟢1）：亮色、暗色都查 .ant-tag 和主按钮的文字对比度（support/contrast.ts，≥ 4.5:1）。
// 首页有主按钮（hero 的"去审批中心领取"、其余待办每行的小按钮），提醒邮箱有三种测试邮件状态标签（发送中 / 已发 / 发送失败）、"还没填"标签。
// 对着没修的构建跑过：亮色"测试邮件已发"2.21、"发送中"2.57，暗色主按钮白字约 2.5，都会失败。
for (const theme of ['light', 'dark'] as const) {
  for (const lang of ['zh-CN', 'en'] as const) {
    test(`文字对比度（${theme} / ${lang}）：首页、提醒邮箱的标签和主按钮都 ≥ 4.5:1`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
      const page = await ctx.newPage();
      await open(page, lang, '/home', TODOS, theme);
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await expect(page.locator('.hero-btn.ant-btn-primary')).toHaveCount(1);
      await expectGoodContrast(page, `${theme} / ${lang} / 首页`);
      await page.goto('/admin/settings/alert-recipients');
      // 发送中、已发（2 个）、发送失败
      await expect(page.getByTestId('test-status')).toHaveCount(4);
      await expectGoodContrast(page, `${theme} / ${lang} / 提醒邮箱`);
      await ctx.close();
    });
  }
}
