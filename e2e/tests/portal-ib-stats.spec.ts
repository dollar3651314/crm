import { chooseOption, dropdownOption, expect, shownSelectDropdown, test, type Locator, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap-2 PR-A 门户（原型 外部门户 ibcomm / ibclients / records / deposit）主流程（真界面、经 Nginx + 真 MySQL）：
// IB 打开"佣金"，统计卡（成交笔数、计佣手数、我拿合计）= 下面明细逐行加；每行写按哪版规则；按状态 / 产品 / 成交号筛，统计跟着变、仍等于明细；
// "名下客户"的本月手数合计 = 每行本月手数加起来，按来源筛跟着变；"资金记录"按交易哈希搜到那一笔、统计卡按搜到的；
// 入金页"请不要重复转账"没有在途时不显示，有一笔到了还在核对的才显示。
// 造数直接写库（算佣、TopUP 回调本身由 crm-app 的契约用例管）：IB 节点、方案 / 链路额度版本、佣金明细、名下账号、成交副本、入金单和回调。
test.setTimeout(150_000);

const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
/** 服务器日（冬令时 UTC+2；e2e 在 12～1 月跑，成交副本按这一天记） */
const SERVER_DAY = 'DATE(UTC_TIMESTAMP(3) + INTERVAL 2 HOUR)';

async function codeFor(email: string): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text)).pop();
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

async function portalLogin(page: Page, email: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/$/);
}

/** 表格里某列（按表头文字找）每行的文字 */
async function column(table: Locator, header: string): Promise<string[]> {
  const heads = await table.locator('thead th').allInnerTexts();
  const idx = heads.findIndex((h) => h.trim() === header);
  expect(idx, `表头里有"${header}"：${heads.join(' | ')}`).toBeGreaterThanOrEqual(0);
  return table.locator('tbody tr.ant-table-row').evaluateAll((rows, i) => rows.map((r) => (r.children[i] as HTMLElement).innerText.trim()), idx);
}

/** "1,234.50" → 分（整数，免得浮点误差） */
const cents = (s: string) => Math.round(Number(s.replace(/[,+]/g, '')) * 100);
const sumCents = (xs: string[]) => xs.reduce((a, x) => a + (x === '—' ? 0 : cents(x)), 0);

/** 统计卡 = 明细逐行加（成交笔数 = 行数；计佣手数、我拿合计 = 两列逐行加） */
async function expectCommissionStatsMatchRows(page: Page, label: string) {
  const table = page.locator('.ant-table').filter({ has: page.getByRole('columnheader', { name: '按哪版规则' }) });
  await expect(page.getByTestId('c-stat-deals')).toBeVisible();
  const lots = await column(table, '手数');
  const amounts = await column(table, '佣金 USDT');
  await expect(page.getByTestId('c-stat-deals'), `${label}：成交笔数 = 明细行数`).toHaveText(String(lots.length));
  expect(cents(await page.getByTestId('c-stat-lots').innerText()), `${label}：计佣手数 = 明细逐行加`).toBe(sumCents(lots));
  expect(cents(await page.getByTestId('c-stat-amount').innerText()), `${label}：我拿合计 = 明细逐行加`).toBe(sumCents(amounts));
  return { rows: lots.length, table };
}

test.beforeEach(() => resetRateLimits());

test('crm-proto-gap-2 H3 / H2 / H1 / 新 14 门户主流程：佣金统计 = 明细逐行加（筛选后也是）、按哪版规则；名下客户本月手数合计 = 行加起来；资金记录按交易哈希搜；入金在途才提示', async ({ page, playwright }) => {
  const tag = randomBytes(4).toString('hex');
  const email = `pg2-${Date.now()}-${tag}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE ${cond};`);
  sql(
    `INSERT INTO kyc_application (customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, submitted_at, decided_at)
     SELECT id, 1, 'APPROVED', 'ID_CARD', UNHEX('00'), REPEAT('a', 64), '0000', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`,
  );
  const me = sql(`SELECT id FROM customer WHERE ${cond};`);
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (${me}, NULL, 1, ${q(`PG${tag}`.toUpperCase())}, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const ib = sql(`SELECT id FROM ib_node WHERE customer_id = ${me};`);
  const planName = `原型补齐方案 ${tag}`;
  sql(`INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (${q(planName)}, 'ACTIVE', 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const plan = sql(`SELECT id FROM rebate_plan WHERE name = ${q(planName)};`);
  sql(`INSERT INTO plan_version (plan_id, version_no, status, content_json, created_by, created_at, updated_at) VALUES (${plan}, 3, 'ACTIVE', JSON_OBJECT(), 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const pv = sql(`SELECT id FROM plan_version WHERE plan_id = ${plan} AND version_no = 3;`);
  sql(`INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, created_by, created_at, updated_at) VALUES (${ib}, 2, 'ACTIVE', 'QUOTA', ${plan}, JSON_OBJECT(), 1, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const cv = sql(`SELECT id FROM chain_quota_version WHERE bottom_ib_id = ${ib} AND version_no = 2;`);

  // 名下：一个直属客户的交易账号（上级是我），本月平仓 1.00 + INOUT 平仓量 0.50；开仓不算
  const login = String(7_700_000 + (parseInt(tag, 16) % 200_000));
  const clientEmail = `pg2-client-${tag}@example.test`;
  sql(`INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, parent_ib_id, created_at, updated_at)`
    + ` VALUES (${q(`C${tag.toUpperCase()}PG2K`)}, ${q(clientEmail)}, ${q(clientEmail)}, 'Rina', 'x', 'TH', 'ACTIVE', '自然流量', ${me}, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const client = sql(`SELECT id FROM customer WHERE email_lc = ${q(clientEmail)};`);
  sql(`INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, opened_at, synced_at) VALUES (${login}, ${client}, 'real\\\\pg2', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  sql(`INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (${login}, ${ib}, NULL, NULL, 'E2E', UTC_TIMESTAMP(3));`);
  const deal0 = 900_000_000 + (parseInt(tag, 16) % 90_000_000);
  const copy = (k: number, action: number, entry: number, vol: number, closed: number) =>
    sql(`INSERT INTO deal_copy (deal, login, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day, symbol_group, seen_after_mt5_utc, raw_json)`
      + ` VALUES (${deal0 + k}, ${login}, 'EURUSD', ${action}, ${entry}, ${vol}, ${closed}, UTC_TIMESTAMP(), UTC_TIMESTAMP(), 2, ${SERVER_DAY}, 'Forex\\\\Major', UTC_TIMESTAMP(), JSON_OBJECT());`);
  copy(1, 1, 1, 10_000, 0);
  copy(2, 0, 2, 30_000, 5_000);
  copy(3, 0, 0, 70_000, 0);

  // 佣金明细：EURUSD 两笔（一笔已结算）、GBPUSD 一笔（没有链路额度版本）、XAUUSD 一笔没配返佣（记 0）
  const item = (k: number, symbol: string, vol: number, amount: string, status: string, reason: string | null, withPlan: boolean, withChain: boolean, minsAgo: number) =>
    sql(`INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, plan_version_id, chain_version_id, reason, status, server_day, settle_day, time_utc)`
      + ` VALUES (${deal0 + k}, ${ib}, 1, ${login}, 'real\\\\pg2', 'Forex\\\\Major', ${q(symbol)}, ${vol}, 6.00, ${amount}, ${withPlan ? pv : 'NULL'}, ${withChain ? cv : 'NULL'}, ${reason ? q(reason) : 'NULL'}, ${q(status)},`
      + ` ${SERVER_DAY}, ${SERVER_DAY}, UTC_TIMESTAMP(3) - INTERVAL ${minsAgo} MINUTE);`);
  item(11, 'EURUSD', 10_000, '6.00', 'SETTLED', null, true, true, 50);
  item(12, 'EURUSD', 5_000, '3.00', 'PENDING', null, true, true, 40);
  item(13, 'GBPUSD', 20_000, '12.50', 'PENDING', null, true, false, 30);
  item(14, 'XAUUSD', 30_000, '0.00', 'PENDING', 'UNCONFIGURED', false, false, 20);

  // 资金记录：一笔入金带 TopUP 回调的交易哈希、一笔没有
  const hash = `e2e${tag}ab12cd34ef${randomBytes(6).toString('hex')}`;
  sql(`INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, provider, provider_event_id, to_chain, created_at, updated_at)`
    + ` VALUES (${q(`PGD${tag}1`)}, 'DEPOSIT', 'RECEIVED', ${me}, 100.00, 'TOPUP', ${q(`pg2-${tag}-1`)}, 'TRC20', UTC_TIMESTAMP(3) - INTERVAL 5 MINUTE, UTC_TIMESTAMP(3) - INTERVAL 5 MINUTE);`);
  sql(`INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, provider, provider_event_id, to_chain, created_at, updated_at)`
    + ` VALUES (${q(`PGD${tag}2`)}, 'DEPOSIT', 'RECEIVED', ${me}, 60.00, 'TOPUP', ${q(`pg2-${tag}-2`)}, 'TRC20', UTC_TIMESTAMP(3) - INTERVAL 6 MINUTE, UTC_TIMESTAMP(3) - INTERVAL 6 MINUTE);`);
  const dep = sql(`SELECT id FROM fund_tx WHERE tx_no = ${q(`PGD${tag}1`)};`);
  const callback = (handle: string, fundTx: string, finance: string, k: number) =>
    sql(`INSERT INTO provider_callback (provider, event_id, callback_type, verify_result, handle_result, fund_tx_id, customer_id, chain, txid, raw_body, received_at_utc, finance_status)`
      + ` VALUES ('TOPUP', ${q(`pg2-cb-${tag}-${k}`)}, 'deposit', 'VALID', ${q(handle)}, ${fundTx}, ${me}, 'TRC20', ${q(hash)}, '{}', UTC_TIMESTAMP(3), ${q(finance)});`);
  callback('ACCEPTED', dep, 'NONE', 1);
  sql(`INSERT INTO deposit_address (customer_id, chain, address, provider, created_at) VALUES (${me}, 'TRC20', ${q(`T${tag.toUpperCase()}PG2ADDR`)}, 'TOPUP', UTC_TIMESTAMP(3));`);

  await page.setViewportSize({ width: 1440, height: 1000 });
  await portalLogin(page, email);

  // ① 佣金：统计 = 明细逐行加；按哪版规则；未配返佣
  await page.goto('/commission');
  await expect(page.getByRole('heading', { level: 1, name: '佣金' })).toBeVisible();
  const all = await expectCommissionStatsMatchRows(page, '全部');
  expect(all.rows).toBe(4);
  await expect(page.getByTestId('c-stat-lots')).toHaveText('6.50');
  await expect(page.getByTestId('c-stat-amount')).toHaveText('21.50');
  const rules = await column(all.table, '按哪版规则');
  expect(rules).toEqual(['未配置', `${planName} v3`, `${planName} v3 · 链路额度 v2`, `${planName} v3 · 链路额度 v2`]);
  await expect(all.table.getByText('未配返佣·记 0', { exact: true })).toHaveCount(1);
  await expect(page.getByTestId('c-unconfigured-note')).toBeVisible();
  await page.screenshot({ path: test.info().outputPath('commission-1440.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/commission 1440');

  // 按状态"待结算"：未配返佣、已结算的都不在，统计跟着变
  await page.getByRole('combobox', { name: '状态' }).click();
  await chooseOption(dropdownOption(await shownSelectDropdown(page), /^待结算$/));
  await expect(page.getByTestId('c-stat-deals')).toHaveText('2');
  await expectCommissionStatsMatchRows(page, '待结算');
  // 再加产品 EURUSD
  await page.getByRole('combobox', { name: '产品' }).click();
  await chooseOption(dropdownOption(await shownSelectDropdown(page), /^EURUSD$/));
  await expect(page.getByTestId('c-stat-deals')).toHaveText('1');
  await expectCommissionStatsMatchRows(page, '待结算 + EURUSD');
  await expect(page.getByTestId('c-stat-amount')).toHaveText('3.00');
  // 清除筛选，按成交号
  for (const id of ['c-status', 'c-symbol']) {
    const sel = page.getByTestId(id); // data-testid 落在 .ant-select 根元素上（RecordsPage.test 同样用法）
    await sel.hover();
    await sel.locator('.ant-select-clear').click();
  }
  await expect(page.getByTestId('c-stat-deals')).toHaveText('4');
  await page.getByTestId('c-deal').fill(String(deal0 + 13));
  await page.getByTestId('c-deal').press('Enter');
  await expect(page.getByTestId('c-stat-deals')).toHaveText('1');
  await expectCommissionStatsMatchRows(page, '成交号');
  await expect(page.getByTestId('c-stat-amount')).toHaveText('12.50');
  // 成交号填了字母：400，提示原因，不留旧行、旧统计
  await page.getByTestId('c-deal').fill('12a');
  await page.getByTestId('c-deal').press('Enter');
  await expect(page.getByTestId('c-bad-filter')).toContainText('成交号只能填数字');
  await expect(page.getByTestId('c-stat-deals')).toHaveCount(0);

  // ② 名下客户：本月手数合计 = 每行加起来（1.00 + 0.50，开仓不算）；按来源筛
  await page.goto('/ib/clients');
  const clients = page.locator('.ant-table');
  await expect(clients.locator('tbody tr.ant-table-row')).toHaveCount(1);
  const lots = await column(clients, '本月手数');
  expect(lots).toEqual(['1.50']);
  await expect(page.getByTestId('ib-clients-stats')).toContainText(`本月手数 ${(sumCents(lots) / 100).toFixed(2)}`);
  await expect(page.getByTestId('ib-clients-stats')).toContainText('交易账号 1 · 直属 1 · 经下级 0');
  await page.screenshot({ path: test.info().outputPath('ib-clients-1440.png'), fullPage: true });
  await page.getByRole('combobox', { name: '来源' }).click();
  await chooseOption(dropdownOption(await shownSelectDropdown(page), /^经下级$/));
  await expect(page.getByTestId('ib-clients-stats')).toContainText('交易账号 0 · 直属 0 · 经下级 0 · 本月手数 0.00');
  await expect(page.getByTestId('empty-filtered')).toBeVisible();

  // ③ 资金记录：按交易哈希的一段搜到那一笔，统计卡按搜到的；行里写交易哈希
  await page.goto('/records');
  await expect(page.getByTestId('rec-count')).toHaveText('2');
  // 搜的是交易哈希中间一段、换成大写（核搜索不分大小写）。这段会原样出现在 web 的访问日志（?q=…）里，
  // 不能和 e2e 补件证件号（F2 / F3 + 10 位大写十六进制，ci.yml"整套日志里没有密钥和证件号"分大小写扫）长得一样：
  // 原来取 slice(5, 17) 以随机 tag 开头，约 1/128 的概率是 F2… / F3…，staging bd3ff567 那一轮就撞上了（crm-staging-red#1）。
  // 现在从固定的 ab12cd34ef 开头，再带 2 位随机，开头永远是 A
  const term = hash.slice(11, 23).toUpperCase();
  expect(term).toMatch(/^AB12CD34EF[0-9A-F]{2}$/);
  expect(term).not.toMatch(/(?<![-\w])F[23][0-9A-F]{10}\b/);
  await page.getByTestId('rec-q').fill(term);
  await page.getByTestId('rec-q').press('Enter');
  await expect(page.getByTestId('rec-count')).toHaveText('1');
  const recRows = page.getByTestId('rec-table').locator('tbody tr.ant-table-row');
  await expect(recRows).toHaveCount(1);
  await expect(recRows.first()).toContainText('+100.00');
  await expect(recRows.first()).toContainText(`交易哈希 ${hash}`);
  await expect(page.getByTestId('rec-dep-sum')).toHaveText('+100.00');
  await expect(page.getByTestId('rec-table')).not.toContainText(`PGD${tag}`);
  await page.screenshot({ path: test.info().outputPath('records-search-1440.png'), fullPage: true });
  // 390 宽：搜索框占满一行、不横滑；卡片里写交易哈希（长串换行）
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(page.getByTestId('rec-card')).toHaveCount(1);
  await expect(page.getByTestId('rec-card').first()).toContainText(hash);
  await expectNoLayoutProblems(page, '/records 390 搜索后');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), '/records 390 横滑').toBe(true);
  await page.setViewportSize({ width: 1440, height: 1000 });

  // ④ 入金页：没有在途 → 不提示；同号不同额进了财务待办（到了还没入账）→ 提示"请不要重复转账"
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-address')).toBeVisible();
  await expect(page.getByTestId('dep-recent-row').first()).toBeVisible();
  await expect(page.getByTestId('dep-wait')).toHaveCount(0);
  callback('DIFFERENT_AMOUNT', 'NULL', 'PENDING', 2);
  await page.reload();
  await expect(page.getByTestId('dep-wait')).toContainText('有 1 笔入金已经到账、正在核对');
  await expect(page.getByTestId('dep-wait')).toContainText('请不要重复转账');

  // 390 宽：佣金页不横滑
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/commission');
  await expect(page.getByTestId('c-stat-deals')).toHaveText('4');
  await page.screenshot({ path: test.info().outputPath('commission-390.png'), fullPage: true });
  // 只量佣金明细这张表（这次改的）：上面"提佣记录"空表的表头 390 宽本来就窄（到 33px、状态 49px），记在遗留，不在这次改
  await expectNoLayoutProblems(page, '/commission 390', { scope: '[data-testid="c-items"]' });
});
