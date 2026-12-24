import { expect, test, type Page } from '../support/fixtures';
import { expectGoodContrast } from '../support/contrast';
import { expectNoLayoutProblems } from '../support/layout';

// 资金管理 › 对账差异（第 6 批 B6-3，#115 审查 🔴1 的对账批次卡 + 差异列表）在真浏览器里的排版：1440 / 1280 / 390 宽 × 中英文，另查浅色 / 深色对比度。
// 页面、样式、Nginx 都是真的；接口换成固定数据（要凑出失败的批次、长失败原因、长客户名、超 24 小时标红，真库里没有这些数据；真对账主流程在 recon.spec.ts）。
// 每个组合先等要量的元素本身到齐再量（#116：等别的元素到齐不等于它到齐）：整页不横滑；批次卡、统计卡、差异（宽屏表格 / 窄屏卡片）都在屏幕内；通用排版检查。

const FIN = { staffId: 7, name: '财务F1', superAdmin: false, testAdmin: false, perms: ['ZJ-01', 'ZJ-06', 'ZJ-09'] };
const LONG_ERR = '整天补拉还没完成：settle_run 没有完成标记（最后一页不是不满），等补拉重试完成后再对 / refill not finished';
const BATCHES = {
  items: [
    { serverDay: '2026-12-09', party: 'MT5', status: 'FAILED', matchCount: 0, diffCount: 0, coverageDone: null, coverageTotal: null, attempt: 2,
      startedAt: '2026-12-09T22:21:05', endedAt: '2026-12-09T22:21:09', error: LONG_ERR, unhandled: 0 },
    { serverDay: '2026-12-08', party: 'TOPUP', status: 'DONE', matchCount: 128, diffCount: 0, coverageDone: 128, coverageTotal: 128, attempt: 1,
      startedAt: '2026-12-08T22:21:05', endedAt: '2026-12-08T22:21:30', error: null, unhandled: 0 },
    { serverDay: '2026-12-08', party: 'MT5', status: 'DONE', matchCount: 1024, diffCount: 2, coverageDone: 1026, coverageTotal: null, attempt: 1,
      startedAt: '2026-12-08T22:21:05', endedAt: '2026-12-08T22:21:09', error: null, unhandled: 2 },
  ],
  total: 3, size: 10, next: null, stats: { batches: 3, failed: 1, running: 0 },
};
const BASE = { serverDay: '2026-12-08', party: 'MT5', detail: null, claimedAt: null, adjustmentFundTxId: null, handleMethod: null, handleReason: null,
  handledAt: null, waitOver3d: false, lastSeenAt: '2026-12-09T07:00:00', seenCount: 1 };
const DIFFS = {
  items: [
    { ...BASE, id: 11, type: 'AMOUNT_MISMATCH', refNo: 'W2M-261208-1000001', customerNo: 'C8M3QZ7KD2X6', customerName: 'Konstantinopolskaya-Wahlberg',
      crmAmount: '100.00', partyAmount: '90.00', status: 'OPEN', foundAt: '2026-12-09T07:00:00', claimedBy: null, claimedByMe: false, overdue: false, actions: ['claim'] },
    { ...BASE, id: 12, type: 'UNKNOWN_LOGIN', refNo: '5400001', customerNo: null, customerName: null, crmAmount: null, partyAmount: null,
      status: 'OPEN', foundAt: '2026-12-07T07:00:00', claimedBy: null, claimedByMe: false, overdue: true, actions: ['claim'] },
    { ...BASE, id: 13, type: 'DEAL_MISSING', refNo: '880013:42', customerNo: 'C8M3QZ7KD2X7', customerName: 'IB 丙', crmAmount: '6.00', partyAmount: null,
      status: 'PROCESSING', foundAt: '2026-12-09T06:00:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, actions: ['release', 'clawback', 'close'],
      clawback: { max: '6.00', suggested: '6.00', exact: true } },
    // B6-6：MT5 → 钱包划转改判完成后的"发起补加调账"（英文按钮最长）
    { ...BASE, id: 14, type: 'CRM_NOT_DONE', refNo: 'M2W-261208-1000002', customerNo: 'C8M3QZ7KD2X8', customerName: 'Sari', crmAmount: '30.00', partyAmount: '30.00',
      status: 'PROCESSING', foundAt: '2026-12-09T06:30:00', claimedBy: '财务F1', claimedByMe: true, overdue: false, handleMethod: 'REJUDGE', actions: ['release', 'addBack'] },
  ],
  total: 4, size: 20, next: null, stats: { diffs: 4, open: 2, overdue: 1, waitOver3d: 0, waiting: 0, done: 0 },
};

async function open(page: Page, lang: 'zh-CN' | 'en', theme: 'light' | 'dark' = 'light', urls: string[] = []) {
  await page.addInitScript(
    ([l, th]) => {
      localStorage.setItem('crm-admin-lang', l);
      localStorage.setItem('crm-admin-theme', th);
    },
    [lang, theme],
  );
  await page.route('**/api/admin/me', (r) => r.fulfill({ json: FIN }));
  await page.route('**/api/admin/notices/badge', (r) => r.fulfill({ json: { unread: 0 } }));
  await page.route('**/api/admin/restore/status', (r) => r.fulfill({ json: { pending: false, restoredAt: null, restorePoint: null } })); // 第 7 批 B7-1 起外壳人人都问恢复状态（红条）
  // 外壳每次都取首页待办（菜单角标）：没接住会打到真后端、没登录 401、整页跳回登录（#115 CI 第一次跑就红在这；本机静态服务对接口回 200 看不出来）
  await page.route('**/api/admin/home/todos', (r) => r.fulfill({ json: { items: [], now: '2026-12-10T10:00:00' } }));
  await page.route('**/api/admin/approvals/badge', (r) => r.fulfill({ json: { n: 0, mine: 0 } }));
  await page.route((u) => u.pathname === '/api/admin/recon/batches', (r) => r.fulfill({ json: BATCHES }));
  // B6-9：后端按时间段查时 stats 回起止；记下列表请求的网址，核对首次请求带 span=30d（前端显式发）
  await page.route((u) => u.pathname === '/api/admin/recon/diffs', (r) => {
    urls.push(r.request().url());
    return r.fulfill({ json: { ...DIFFS, stats: { ...DIFFS.stats, from: '2026-11-11', to: '2026-12-10' } } });
  });
  await page.goto('/admin/funds/recon');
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
    test(`对账差异排版 ${width} 宽（${lang}）：时间下拉默认近 30 天、首次请求带 span=30d（B6-9）；批次卡 3 张、统计卡 6 张、差异（宽屏表格 / 窄屏卡片）都在屏幕内，不横滑（B6-3 #115）`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width, height: 900 } });
      const page = await ctx.newPage();
      const label = (p: string) => `${lang} / ${width} / ${p}`;
      const urls: string[] = [];
      await open(page, lang, 'light', urls);
      // 先等要量的元素本身到齐（#116）
      await expect(page.getByTestId('recon-batch')).toHaveCount(3);
      await expect(page.locator('[data-testid=recon-stats] .kpi')).toHaveCount(6);
      await expect(page.getByTestId('recon-batch').first()).toContainText(LONG_ERR);
      // B6-9 LB-2（AC-35-06 L3）：时间下拉默认近 30 天、范围提示、首次请求带 span=30d
      await expect(page.getByTestId('span')).toContainText(lang === 'en' ? 'Last 30 days' : '近 30 天');
      await expect(page.getByTestId('range-hint')).toHaveCount(1);
      expect(urls[0] && new URL(urls[0]).searchParams.get('span'), label('首次请求带 span')).toBe('30d');
      if (width > 860) {
        await expect(page.locator('.ant-table-tbody tr.ant-table-row')).toHaveCount(4);
        await expect(page.locator('.ant-table-tbody tr.row-danger')).toHaveCount(1);
        await expect(page.getByTestId('recon-diff-card')).toHaveCount(0);
        await expect(page.locator('.ant-table-tbody tr.ant-table-row').nth(3).getByRole('button')).toHaveCount(2);
      } else {
        await expect(page.getByTestId('recon-diff-card')).toHaveCount(4);
        await expect(page.locator('[data-testid=recon-diff-card].row-danger')).toHaveCount(1);
        await expect(page.locator('.ant-table')).toHaveCount(0);
        await expect(page.getByTestId('recon-diff-card').nth(2).getByRole('button')).toHaveCount(3);
        await expect(page.getByTestId('recon-diff-card').nth(3).getByRole('button')).toHaveCount(2);
      }
      await noPageScroll(page, label('对账差异'));
      await inside(page, '[data-testid=recon-batch]', width, label('批次卡'), 3);
      await inside(page, '[data-testid=recon-batch] .ant-btn', width, label('批次卡按钮'), 3);
      await inside(page, '[data-testid=recon-stats] .kpi', width, label('统计卡'), 6);
      await inside(page, '[data-testid=span]', width, label('时间下拉'), 1);
      await inside(page, '[data-testid=range-hint]', width, label('范围提示'), 1);
      if (width <= 860) {
        await inside(page, '[data-testid=recon-diff-card]', width, label('差异卡片'), 4);
        await inside(page, '[data-testid=recon-diff-card] .ant-btn', width, label('差异卡片按钮'), 6);
        // 窄屏批次卡一张一行：每张从同一个左边开始、上下排
        const xs = await page.getByTestId('recon-batch').evaluateAll((es) => es.map((e) => Math.round(e.getBoundingClientRect().x)));
        expect(new Set(xs).size, label('批次卡一张一行')).toBe(1);
      }
      await expectNoLayoutProblems(page, label('对账差异'));
      await ctx.close();
    });
  }
}

for (const theme of ['light', 'dark'] as const) {
  for (const lang of ['zh-CN', 'en'] as const) {
    test(`对账差异对比度（${theme} / ${lang}）：失败原因、未处理、标红行的字都看得清`, async ({ browser }) => {
      const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
      const page = await ctx.newPage();
      await open(page, lang, theme);
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await expect(page.getByTestId('recon-batch')).toHaveCount(3);
      await expect(page.locator('.ant-table-tbody tr.row-danger')).toHaveCount(1);
      await expectGoodContrast(page, `${theme} / ${lang} / 对账差异`);
      await ctx.close();
    });
  }
}
