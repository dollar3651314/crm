import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap-2 PR-B（原型 内部后台 customers / commission / ibapps / risk / mt5 产品）：真后端、真浏览器，统计卡 = 下面明细逐行数 / 加。
// ① 客户列表（H6）：按国家筛到本用例自己的 3 位客户，今日新增 / 已入金 / 钱包余额合计 和每行钱包余额、MT5 账号数对上；
// ② 佣金与日结（H10）：按交易账号筛到自己的 4 笔成交（5 条明细，一笔分两层），成交笔数 / 手数合计（一笔只算一次）/ 佣金合计 / 未配返佣对上；"未配返佣"标签只列未配返佣；
// ③ IB 申请（H11）、风控限制（H13）、MT5 产品（H16）：接口按页取完全部，统计 = 逐行数；页面上的统计卡和接口一样。
// 造数直接写库（各自的写入界面另有用例）。截图 1440 / 390 放在测试输出目录。
test.setTimeout(180_000);

const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

/** 鼠标移开"查询"按钮，等它的颜色过渡（antd 0.2 秒）放完再量对比度 */
async function settleQueryButton(page: Page) {
  await page.mouse.move(0, 0);
  await page.getByRole('button', { name: '查询' }).evaluate((el) => Promise.all(el.getAnimations().map((a) => a.finished)));
}

function customer(tag: string, who: string, country: string): string {
  // 客户号照真实格式（C + 大写字母数字、不带横杠）：带横杠的长串在客户列会按横杠折成三行，被排版检查报"被挤成竖条"（#268 CI 第 1 次）
  const no = `CS${tag.toUpperCase()}${who}`;
  const email = `stats-${tag}-${who.toLowerCase()}@example.test`;
  sql(`INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)`
    + ` VALUES (${q(no)}, ${q(email)}, ${q(email)}, ${q(`统计E2E ${who}`)}, 'x', ${q(country)}, 'ACTIVE', 'NATURAL', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  return sql(`SELECT id FROM customer WHERE customer_no = ${q(no)};`);
}

type Row = Record<string, unknown>;
interface ApiPage { items: Row[]; next: string | null; total: number; stats: Record<string, unknown> }

/** 按页取完（每页 50），返回全部行和第一页的统计（统计按全部算，不随翻页变） */
async function all(page: Page, url: string): Promise<{ rows: Row[]; stats: Record<string, unknown> }> {
  const rows: Row[] = [];
  let after: string | null = null;
  let stats: Record<string, unknown> | null = null;
  for (let i = 0; i < 40; i++) {
    const res = await page.request.get(`${url}${url.includes('?') ? '&' : '?'}size=50${after ? `&after=${encodeURIComponent(after)}` : ''}`);
    expect(res.status(), url).toBe(200);
    const p = (await res.json()) as ApiPage;
    rows.push(...p.items);
    if (stats) expect(p.stats, `${url} 翻页统计不变`).toMatchObject(Object.fromEntries(Object.entries(stats).filter(([k]) => k !== 'from' && k !== 'to')));
    stats = stats ?? p.stats;
    if (!p.next) return { rows, stats };
    after = p.next;
  }
  throw new Error(`${url} 40 页还没取完`);
}

const count = (rows: Row[], f: (r: Row) => boolean) => rows.filter(f).length;

test('crm-proto-gap-2 PR-B：客户列表、佣金与日结、IB 申请、风控、MT5 产品的统计卡 = 明细逐行算', async ({ page }) => {
  resetRateLimits();
  const tag = randomBytes(3).toString('hex');
  const country = 'QX';
  const sa = seedStaff(`超管统计${tag}`, 'sa');

  // ── 造数 ──
  const [c1, c2, c3] = ['A', 'B', 'C'].map((w) => customer(tag, w, country));
  sql(`INSERT INTO wallet (customer_id, kind, balance, frozen, debt, created_at, updated_at) VALUES (${c1}, 'MAIN', 1250.50, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),`
    + ` (${c1}, 'COMMISSION', 99.00, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)), (${c2}, 'MAIN', 20.25, 0, 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  // 每个钱包配一条入账流水（余额 = 流水合计）：只写余额不写流水，钱包核对会报"钱包核对不一致"高级提醒，
  // 首页待办多出一条，把后面跑的 alerts.spec 的角标数带歪（#268 CI 第 3 次）
  sql(`INSERT INTO wallet_ledger (wallet_id, fund_tx_id, kind, before_balance, delta, after_balance, before_frozen, after_frozen, before_debt, after_debt, at_utc)`
    + ` SELECT id, NULL, 'CREDIT', 0, balance, balance, 0, 0, 0, 0, UTC_TIMESTAMP(3) FROM wallet WHERE customer_id IN (${c1}, ${c2});`);
  const login0 = 7_200_000_000 + Number.parseInt(tag, 16) % 10_000_000;
  // MT5 账号数：不往 mt_account 写（会被定时同步当成"crm 有、MT5 没有"报提醒，影响别的用例）；按状态数的口径在 CustomerListStatsTest
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (${c2}, NULL, 1, NULL, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),`
    + ` (${c3}, NULL, 1, NULL, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const ibA = sql(`SELECT id FROM ib_node WHERE customer_id = ${c2};`);
  const ibB = sql(`SELECT id FROM ib_node WHERE customer_id = ${c3};`);
  const deal = 9_200_000_000 + Number.parseInt(tag, 16) % 10_000_000;
  const item = (d: number, ib: string, layer: number, sym: string, vol: number, amount: string, reason: string | null) =>
    `(${d}, ${ib}, ${layer}, ${login0}, 'real\\\\qx', 'Forex\\\\Major', ${q(sym)}, ${vol}, 6.00, ${amount}, ${reason ? q(reason) : 'NULL'}, 'PENDING',`
    + ' DATE(UTC_TIMESTAMP()), DATE(UTC_TIMESTAMP()), UTC_TIMESTAMP(3) - INTERVAL 1 HOUR)';
  sql('INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, reason, status, server_day, settle_day, time_utc) VALUES '
    + [item(deal + 1, ibA, 1, 'EURUSD', 10_000, '6.00', null), item(deal + 1, ibB, 2, 'EURUSD', 10_000, '3.00', null), item(deal + 2, ibA, 1, 'EURUSD', 5_000, '3.00', null),
      item(deal + 3, ibA, 1, 'XAUUSD', 30_000, '0.00', 'UNCONFIGURED'), item(deal + 4, ibB, 1, 'XAUUSD', 2_500, '0.00', 'UNCONFIGURED')].join(', ') + ';');
  const apps = ['PENDING', 'APPROVED', 'REJECTED', 'WITHDRAWN'];
  apps.forEach((s, k) => sql(`INSERT INTO ib_application (order_no, status, customer_id, source, initiator_staff_id, plan_id, draft_json, created_at, updated_at)`
    + ` VALUES (${q(`SP${tag}${k}`)}, ${q(s)}, ${c1}, 'ADMIN', ${sa.id}, 1, '{}', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`));
  for (const [type, status] of [['WITHDRAWAL', 'ACTIVE'], ['WITHDRAWAL', 'RELEASED'], ['COMMISSION_FREEZE', 'ACTIVE']]) {
    sql(`INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)`
      + ` VALUES (${c3}, ${q(type)}, ${q(status)}, '统计E2E', 'STAFF', '统计', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  }
  const sym = `ST${tag}`.toUpperCase();
  sql(`INSERT INTO mt_symbol (symbol, description, path, digits, contract_size, first_seen_at, changed_at, synced_at) VALUES (${q(sym)}, 'stats e2e', 'Forex\\\\E2E', 5, 100000, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);

  await page.setViewportSize({ width: 1440, height: 900 });
  await login(page, sa);

  // ── ① 客户列表：按国家筛到自己的 3 位 ──
  await page.goto('/admin/customers');
  await page.getByLabel('国家代码').fill(country);
  await page.getByLabel('国家代码').press('Enter');
  const table = page.getByRole('table');
  await expect(table.getByText('统计E2E C', { exact: true })).toBeVisible();
  const rows = table.locator('tbody tr.ant-table-row');
  await expect(rows).toHaveCount(3);
  const walletCells = await table.getByTestId('cust-wallet').allTextContents();
  const walletSum = walletCells.reduce((s, v) => s + Number(v.replace(/,/g, '')), 0);
  expect(walletSum, '主钱包合计（佣金钱包不算）').toBeCloseTo(1270.75, 2);
  await expect(page.getByTestId('kpi-today-new')).toContainText('3');
  await expect(page.getByTestId('kpi-funded')).toContainText('0');
  await expect(page.getByTestId('kpi-wallet-sum')).toContainText('1,270.75');
  const rowA = rows.filter({ hasText: '统计E2E A' });
  await expect(rowA.getByTestId('cust-mt-accounts')).toHaveText('0');
  await expect(rowA.getByTestId('cust-wallet')).toHaveText('1,250.50');
  await page.screenshot({ path: test.info().outputPath('customers-1440.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/customers 统计卡 1440');

  // ── ② 佣金与日结：按交易账号筛到自己的 4 笔成交 ──
  await page.goto('/admin/commission');
  await page.getByLabel('交易账号').first().fill(String(login0));
  await page.getByRole('button', { name: '查询' }).click();
  const stats = page.getByTestId('comm-stats');
  await expect(stats).toContainText('明细条数：5');
  await expect(stats).toContainText('成交笔数：4');
  await expect(page.getByTestId('comm-stat-lots')).toHaveText('手数合计：4.75');
  await expect(stats).toContainText('佣金合计 USDT：12.00');
  await expect(page.getByTestId('comm-stat-norule')).toHaveText('未配返佣：2');
  const api = await all(page, `/api/admin/commission/items?span=30d&login=${login0}`);
  const lotsByDeal = new Map(api.rows.map((r) => [String(r.deal), Number(r.lots)]));
  expect([...lotsByDeal.values()].reduce((s, v) => s + v, 0), '接口：手数合计 = 每笔成交一次').toBeCloseTo(Number(api.stats.lots), 2);
  expect(api.stats.deals).toBe(lotsByDeal.size);
  expect(api.stats.unconfigured).toBe(new Set(api.rows.filter((r) => r.reason === 'UNCONFIGURED').map((r) => String(r.deal))).size);
  // 量之前把鼠标移开、等按钮颜色过渡放完：刚点完"查询"鼠标还停在按钮上，量到的是悬停色或过渡中的颜色
  // （#328b7e / #308a7d 白字 4.1:1，全站主按钮的悬停色，不是本 PR 改的，记遗留）
  await settleQueryButton(page);
  await page.screenshot({ path: test.info().outputPath('commission-1440.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/commission 1440');
  await page.goto('/admin/commission?tab=norule');
  await expect(page.getByRole('heading', { name: '未配返佣的成交' })).toBeVisible();
  await page.getByLabel('交易账号').first().fill(String(login0));
  await page.getByRole('button', { name: '查询' }).click();
  await expect(page.getByTestId('comm-stats')).toContainText('明细条数：2');
  await expect(page.getByTestId('comm-stat-lots')).toHaveText('手数合计：3.25');
  // 两行都在；整页都是未配返佣，状态列不再重复打"未配返佣"标签（省列宽，1440 宽下层、手数不被挤窄）
  await expect(page.locator('.ant-table-tbody tr.ant-table-row')).toHaveCount(2);
  await expect(page.getByRole('table').getByText('未配返佣', { exact: true })).toHaveCount(0);
  await settleQueryButton(page);
  await page.screenshot({ path: test.info().outputPath('commission-norule-1440.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/commission?tab=norule 1440');

  // ── ③ IB 申请、风控、MT5 产品：接口取完全部，统计 = 逐行数；页面统计卡和接口一样 ──
  const ia = await all(page, '/api/admin/ib/applications?span=30d');
  expect(ia.stats.total).toBe(ia.rows.length);
  for (const [k, s] of [['pending', 'PENDING'], ['approved', 'APPROVED'], ['rejected', 'REJECTED'], ['withdrawn', 'WITHDRAWN']]) {
    expect(ia.stats[k], `IB 申请 ${k}`).toBe(count(ia.rows, (r) => r.status === s));
  }
  expect(Number(ia.stats.withdrawn)).toBeGreaterThanOrEqual(1);
  await page.goto('/admin/ibapps');
  await expect(page.getByTestId('kpi-ia-total')).toContainText(String(ia.stats.total));
  await expect(page.getByTestId('kpi-ia-withdrawn')).toContainText(String(ia.stats.withdrawn));
  await page.screenshot({ path: test.info().outputPath('ibapps-1440.png'), fullPage: true });

  // 风控统计卡用 staging #273 的口径（stats.cards：现在生效中的条数，不跟筛选走）；明细取"生效中 + 全部时间"逐行数
  const rk = await all(page, '/api/admin/risk/restrictions?status=ACTIVE&span=all');
  const cards = rk.stats.cards as Record<string, number>;
  expect(cards.active).toBe(rk.rows.length);
  expect(cards.WITHDRAWAL).toBe(count(rk.rows, (r) => r.type === 'WITHDRAWAL'));
  expect(cards.COMMISSION_FREEZE).toBe(count(rk.rows, (r) => r.type === 'COMMISSION_FREEZE'));
  expect(cards.OPEN_ACCOUNT_BAN).toBe(count(rk.rows, (r) => r.type === 'OPEN_ACCOUNT_BAN'));
  expect(cards.WITHDRAWAL).toBeGreaterThanOrEqual(1);
  await page.goto('/admin/risk');
  await expect(page.getByTestId('kpi-active')).toContainText(String(cards.active));
  await expect(page.getByTestId('kpi-freeze')).toContainText(String(cards.COMMISSION_FREEZE));
  await page.screenshot({ path: test.info().outputPath('risk-1440.png'), fullPage: true });

  const ms = await all(page, '/api/admin/mt/symbols');
  expect(ms.stats.total).toBe(ms.rows.length);
  expect(ms.stats.fresh).toBe(count(ms.rows, (r) => r.isNew === true));
  expect(ms.stats.changed).toBe(count(ms.rows, (r) => r.changed === true));
  const mine = ms.rows.find((r) => r.symbol === sym);
  expect(mine).toMatchObject({ contractSize: '100000', isNew: true, changed: true });
  await page.goto('/admin/mt5/symbols');
  await expect(page.getByTestId('kpi-sym-new')).toContainText(String(ms.stats.fresh));
  await expect(page.getByTestId('kpi-sym-changed')).toContainText(String(ms.stats.changed));
  await page.screenshot({ path: test.info().outputPath('mt-symbols-1440.png'), fullPage: true });

  // ── 390 宽：客户列表、佣金统计卡不横滑 ──
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/admin/commission?tab=norule');
  await expect(page.getByTestId('comm-stat-norule')).toBeVisible();
  await page.screenshot({ path: test.info().outputPath('commission-norule-390.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/commission?tab=norule 390');
  await page.goto('/admin/mt5/symbols');
  await expect(page.getByTestId('kpi-sym-changed')).toBeVisible();
  await page.screenshot({ path: test.info().outputPath('mt-symbols-390.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/mt5/symbols 390');
});
