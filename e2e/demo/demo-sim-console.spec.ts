import { expect, test, type Page } from '../support/fixtures';
import { sql } from '../support/backend';
import { adminLogin, CREDS, customer, portalLogin, q } from './demo-support';

// 后台"模拟入金 / 交易（仅测试环境）"页（crm-sim-console#1）：测试经理（超管）自己点，不再找 Amos 上服务器执行 sudo crm topup-sim / demo-trade。
// 真的经 Nginx → crm-app → compose 内网 → mt5-sim 的 /sim/ 控制接口，用演示数据（scripts/demo-seed-ci.sh 灌好的演示管理员、Budi：挂在一级 IB Somchai 名下，
// 有 MT5 账号、灌数时在 TRC20 入过金）。
// ① 主流程：超管登录 → 菜单"模拟入金 / 交易" → 模拟入金 → 门户钱包到账；模拟一笔交易（默认 0.1 手、+25、持仓 0.1）→ 门户持仓多 1 → 上级 IB 出佣金。
// ② 其余几项：回调重放只入账一次、TopUP 暂停 / 恢复、改持仓那笔成交的手数。
// ③ 意外情况都被拒、而且不留副作用：参数不对、客户不存在、没有 MT5 账号、保证金不够、没登录——钱包、入金单、回调记录、MT5 持仓、模拟器到账笔数都不变。
// 非超管 403、模拟器没起、生产 profile 不注册：crm-app 的 SimConsoleTest、SimConsoleProdTest、ProductionGuardTest 管。

const LOT_RATE = 5; // 演示返佣方案一级 IB 每手 5.00（mt5-sim DemoSeeder.ibApply）
const BASE = '/api/admin/sim-console';

type Account = { login: number; positions: number | null };

const balance = async (p: Page) => Number((await (await p.request.get('/api/portal/auth/me')).json()).mainBalance);
const accounts = async (p: Page): Promise<Account[]> => (await (await p.request.get('/api/portal/accounts')).json()).accounts;
const items = (deal: number) => sql(`SELECT COUNT(*), IFNULL(SUM(amount), 0) FROM commission_item WHERE deal = ${deal};`).split('\t');
const audits = () => Number(sql(`SELECT COUNT(*) FROM audit_log WHERE action = '模拟器操作';`));

/** 点一个操作按钮，等后端回来，返回结果那一块的文字 */
async function act(page: Page, button: string, path: string, block: string): Promise<string> {
  const res = page.waitForResponse((r) => new URL(r.url()).pathname === path && r.request().method() === (path === BASE || path.startsWith(`${BASE}/deals/`) ? 'GET' : 'POST'));
  await page.getByTestId(button).click();
  expect((await res).status()).toBe(200);
  const box = page.getByTestId(`sim-con-${block}-text`);
  await expect(box).toBeVisible();
  return box.innerText();
}

/** 进"模拟入金 / 交易"页：等进页面自动查的状态回来（按钮在请求回来之前是灰的） */
async function openConsole(page: Page) {
  const first = page.waitForResponse((r) => new URL(r.url()).pathname === BASE);
  await page.getByTestId('menu-sim-console').click();
  await expect(page).toHaveURL(/\/admin\/sim-console$/);
  expect((await first).status()).toBe(200);
  await expect(page.getByTestId('sim-con-status-text')).toContainText('TopUP 模拟器：在跑');
  await expect(page.getByTestId('sim-con-deposit')).toBeEnabled();
}

/** 模拟器里的到账笔数（状态那块的"到账 N 笔"） */
async function simDeposits(page: Page): Promise<number> {
  const text = await act(page, 'sim-con-status', BASE, 'status');
  const m = text.match(/到账 (\d+) 笔/);
  expect(m, text).toBeTruthy();
  return Number(m![1]);
}

test('主流程：超管在后台模拟入金 → 门户钱包到账；模拟一笔交易 → 门户持仓多 1 → 上级 IB 出佣金；每次操作记审计；回调重放只入一次、暂停 / 恢复、改成交手数', async ({ page, browser }) => {
  test.setTimeout(600_000);
  const budi = customer('budi');
  const portal = await (await browser.newContext()).newPage();
  await portalLogin(portal, budi.email);
  const before = await balance(portal);
  const [acc0] = await accounts(portal);
  expect(acc0, 'Budi 灌数时开过 MT5 账号').toBeTruthy();
  const positions0 = acc0.positions ?? 0;
  const audits0 = audits();

  await adminLogin(page);
  await openConsole(page);

  // ① 模拟入金：客户号照后台显示的 4-4-4 分段、带空格输
  const spaced = `${budi.customerNo.slice(0, 4)} ${budi.customerNo.slice(4, 8)} ${budi.customerNo.slice(8)}`;
  await page.getByTestId('sim-con-deposit-no').fill(spaced);
  await page.getByTestId('sim-con-deposit-amount').fill('123.45');
  const dep = await act(page, 'sim-con-deposit', `${BASE}/deposit`, 'deposit');
  expect(dep).toContain('✓ 已发到账回调，crm-app 收下了（123.45 USDT，TRC20）');
  const evt = dep.match(/事件号 (evt_[A-Za-z0-9]+)/)?.[1];
  expect(evt, dep).toBeTruthy();
  await expect(page.getByTestId('sim-con-deposit-raw')).toContainText(evt!);
  await expect.poll(() => balance(portal), { timeout: 20_000 }).toBeCloseTo(before + 123.45, 2);
  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE provider = 'TOPUP' AND provider_event_id = ${q(evt!)};`), '入金单一张').toBe('1');
  await page.screenshot({ path: 'test-results/sim-console-deposit.png', fullPage: true });

  // ② 模拟一笔交易：只填客户号，其余用默认（EURUSD 0.10 手、+25.00、持仓 0.10）
  await page.getByTestId('sim-con-trade-target').fill(budi.customerNo);
  await expect(page.getByTestId('sim-con-trade-lots')).toHaveValue('0.10');
  await expect(page.getByTestId('sim-con-trade-profit')).toHaveValue('25.00');
  await expect(page.getByTestId('sim-con-trade-hold')).toHaveValue('0.10');
  const tr = await act(page, 'sim-con-trade', `${BASE}/trade`, 'trade');
  expect(tr).toContain(`✓ 已在 MT5 模拟器里给客户 ${budi.customerNo}（MT5 登录号 ${acc0.login}）造好成交`);
  expect(tr).toMatch(/盈亏 \+25\.00/);
  expect(tr).toContain('这个客户有上级 IB');
  const deal = Number(tr.match(/已平仓：.*（成交号 (\d+)、(\d+)）/)?.[2]);
  expect(deal, tr).toBeGreaterThan(0);
  const holdDeal = Number(JSON.parse((await page.getByTestId('sim-con-trade-raw').textContent()) ?? '').answer.open.deal);
  expect(holdDeal).toBeGreaterThan(deal);
  await expect.poll(async () => (await accounts(portal)).find((a) => a.login === acc0.login)?.positions, { timeout: 30_000 }).toBe(positions0 + 1);
  await page.screenshot({ path: 'test-results/sim-console-trade.png', fullPage: true });
  // crm-sim-console#2：打开页面读状态（GET）不记审计，只有入金、交易这两次写操作各一条
  expect(audits() - audits0, '入金 1 次 + 交易 1 次，各一条审计；读状态不记').toBe(2);
  expect(sql(`SELECT JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.simOp')) FROM audit_log WHERE action = '模拟器操作' ORDER BY id DESC LIMIT 1;`)).toBe('模拟一笔交易');

  // ③ 回调重放：同一个事件号原样再发 → crm 只入账一次
  await page.getByTestId('sim-con-replay-event').fill(evt!);
  const rp = await act(page, 'sim-con-replay', `${BASE}/replay`, 'replay');
  expect(rp).toContain(`已把到账回调 ${evt} 原样再发一次`);
  expect(rp).toContain('DUPLICATE_SAME');
  await page.waitForTimeout(2_000);
  expect(await balance(portal), '重放不再入账').toBeCloseTo(before + 123.45, 2);

  // ④ 暂停 / 恢复：状态里看得到"暂停服务中"，恢复后没有
  expect(await act(page, 'sim-con-pause-on', `${BASE}/pause`, 'pause')).toContain('✓ TopUP 模拟器已暂停服务');
  expect(await act(page, 'sim-con-status', BASE, 'status')).toContain('⚠ 暂停服务中');
  expect(await act(page, 'sim-con-pause-off', `${BASE}/pause`, 'pause')).toBe('✓ TopUP 模拟器已恢复服务');
  expect(await act(page, 'sim-con-status', BASE, 'status')).not.toContain('暂停服务中');

  // ⑤ 改持仓那笔（开仓，不算佣金）成交的手数：模拟器收下；没有的成交号照实说没改
  await page.getByTestId('sim-con-deal-no').fill(String(holdDeal));
  await page.getByTestId('sim-con-deal-lots').fill('0.2');
  expect(await act(page, 'sim-con-deal', `${BASE}/deal-lots`, 'deal')).toContain(`✓ 已把模拟器里成交 ${holdDeal} 的手数改成 0.2`);
  await page.getByTestId('sim-con-deal-no').fill('999999999');
  expect(await act(page, 'sim-con-deal', `${BASE}/deal-lots`, 'deal')).toMatch(/^✗ 没改（模拟器回 200 .*）：deal 不存在/);

  // ⑤b 查看某笔成交（crm-sim-console#2，只读）：刚改过的持仓成交是 0.2 手；没有的照实说查不到；GET 不记审计
  const audits1 = audits();
  await page.getByTestId('sim-con-view-no').fill(String(holdDeal));
  expect(await act(page, 'sim-con-view', `${BASE}/deals/${holdDeal}`, 'view')).toContain(`成交 ${holdDeal}：MT5 登录号 ${acc0.login}，EURUSD 买，开仓 0.2 手`);
  await page.getByTestId('sim-con-view-no').fill('999999999');
  expect(await act(page, 'sim-con-view', `${BASE}/deals/999999999`, 'view')).toMatch(/^✗ 查不到（模拟器回 200 .*）：deal 不存在/);
  expect(audits(), '查看成交不记审计').toBe(audits1);

  // ⑥ 佣金：平仓那笔 0.10 手 × 5.00 = 0.50（算佣每 15 秒一轮、只算 MT5 时间 2 分钟前的成交）
  await expect.poll(() => items(deal)[0], { timeout: 300_000, intervals: [5_000] }).toBe('1');
  expect(Number(items(deal)[1])).toBeCloseTo(0.1 * LOT_RATE, 2);
});

test('意外情况都被拒、不留副作用：参数不对、客户不存在、没有 MT5 账号、保证金不够、没登录——钱包、入金单、回调记录、持仓、模拟器到账笔数都不变', async ({ page, browser, playwright }) => {
  test.setTimeout(240_000);
  const budi = customer('budi');
  const noAcc = CREDS.customers.find((c) => c.state.startsWith('只注册'));
  expect(noAcc, '演示数据里有只注册、没开 MT5 账号的客户').toBeTruthy();
  const portal = await (await browser.newContext()).newPage();
  await portalLogin(portal, budi.email);
  const bal0 = await balance(portal);
  const acc0 = (await accounts(portal))[0];
  const fundTx = () => sql(`SELECT COUNT(*) FROM fund_tx WHERE provider = 'TOPUP';`);
  const callbacks = () => sql('SELECT COUNT(*) FROM provider_callback;');
  const fundTx0 = fundTx();
  const callbacks0 = callbacks();

  await adminLogin(page);
  await openConsole(page);
  const dep0 = await simDeposits(page);

  // 参数不对：400，页面显示和命令行同一句提示，什么都没发
  await page.getByTestId('sim-con-deposit-no').fill(budi.customerNo);
  await page.getByTestId('sim-con-deposit-amount').fill('12abc');
  const bad = page.waitForResponse((r) => new URL(r.url()).pathname === `${BASE}/deposit`);
  await page.getByTestId('sim-con-deposit').click();
  expect((await bad).status()).toBe(400);
  await expect(page.getByTestId('sim-con-deposit-error')).toHaveText('金额要是大于 0 的数字（最多 6 位小数），例如 1000 或 250.5');
  // 金额 0 也拒（crm-sim-console#2：和回调重放、命令行一样要大于 0）
  await page.getByTestId('sim-con-deposit-amount').fill('0');
  const zero = page.waitForResponse((r) => new URL(r.url()).pathname === `${BASE}/deposit`);
  await page.getByTestId('sim-con-deposit').click();
  expect((await zero).status()).toBe(400);
  await expect(page.getByTestId('sim-con-deposit-error')).toHaveText('金额要是大于 0 的数字（最多 6 位小数），例如 1000 或 250.5');

  // 客户不存在
  await page.getByTestId('sim-con-deposit-no').fill('C000 0000 0000');
  await page.getByTestId('sim-con-deposit-amount').fill('50');
  expect(await act(page, 'sim-con-deposit', `${BASE}/deposit`, 'deposit')).toBe('✗ 没有客户 C00000000000（客户号在门户右上角、后台客户列表里）');
  await page.getByTestId('sim-con-trade-target').fill('C00000000000');
  expect(await act(page, 'sim-con-trade', `${BASE}/trade`, 'trade')).toBe('✗ 没有客户 C00000000000（客户号在门户右上角、后台客户列表里）');

  // 没有 MT5 账号
  await page.getByTestId('sim-con-trade-target').fill(noAcc!.customerNo);
  expect(await act(page, 'sim-con-trade', `${BASE}/trade`, 'trade')).toBe(`✗ 客户 ${noAcc!.customerNo} 还没有 MT5 账号：先在门户"账户"页开一个（或后台代开），再造成交`);

  // 保证金不够：100 手 EURUSD
  await page.getByTestId('sim-con-trade-target').fill(String(acc0.login));
  await page.getByTestId('sim-con-trade-lots').fill('100');
  const nm = await act(page, 'sim-con-trade', `${BASE}/trade`, 'trade');
  expect(nm).toMatch(/^✗ 没有造（模拟器回 409）：保证金不够开 100(\.0)? 手/);
  await expect(page.getByTestId('sim-con-trade-result')).toContainText('没有成功');
  await page.screenshot({ path: 'test-results/sim-console-refused.png', fullPage: true });

  // 没登录：接口 401
  const anon = await playwright.request.newContext({ baseURL: test.info().project.use.baseURL });
  expect((await anon.post(`${BASE}/deposit`, { data: { customerNo: budi.customerNo, amount: '50' } })).status()).toBe(401);
  expect((await anon.post(`${BASE}/trade`, { data: { target: budi.customerNo } })).status()).toBe(401);
  await anon.dispose();

  // 都没有副作用
  await page.waitForTimeout(2_000);
  expect(await balance(portal), '钱包没变').toBeCloseTo(bal0, 2);
  expect(fundTx(), '没有新的入金单').toBe(fundTx0);
  expect(callbacks(), '没有新的回调记录').toBe(callbacks0);
  const acc1 = (await accounts(portal)).find((a) => a.login === acc0.login)!;
  expect(acc1.positions, '持仓没变').toBe(acc0.positions);
  expect(await simDeposits(page), '模拟器里的到账笔数没变').toBe(dep0);
});
