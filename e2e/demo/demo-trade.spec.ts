import { expect, test, type Page } from '../support/fixtures';
import { sql } from '../support/backend';
import { adminLogin, crm, crmStatus, customer, portalLogin } from './demo-support';

// 给客户造成交（crm-demo-env#4，验收清单 A8"交易"）：Amos 在测试服执行 `sudo crm demo-trade <客户号>` → mt5-sim 里 1 笔已平仓 + 1 笔持仓 →
// 门户"账户"页看到持仓、净值，后台"立即同步"后余额对上 → 客户的上级 IB 按演示返佣方案出佣金明细（IB 门户"佣金"页、后台"佣金与日结 › 佣金明细"）。
// 前提：scripts/demo-seed-ci.sh 已灌好演示数据（Anan 挂在一级 IB Somchai 名下，演示方案每手 5.00；整套 compose.build.yml 算佣每 15 秒一轮，
// 只算 MT5 时间 2 分钟前的成交，所以佣金要等 2 分多钟）。再加意外情况：客户不存在、没有 MT5 账号、亏损超过余额、保证金不够、重复执行不重复计佣。

const LOT_RATE = 5; // 演示返佣方案一级 IB 每手 5.00（mt5-sim DemoSeeder.ibApply）

type Account = { login: number; balance: string | number; equity: number | null; positions: number | null };

async function accounts(page: Page): Promise<Account[]> {
  return (await (await page.request.get('/api/portal/accounts')).json()).accounts;
}

/** 输出里的成交号：已平仓那行"成交号 <开仓>、<平仓>" */
function closedDeal(out: string): number {
  const m = out.match(/已平仓：.*（成交号 (\d+)、(\d+)）/);
  if (!m) throw new Error(`crm demo-trade 的输出里没有成交号：\n${out}`);
  return Number(m[2]);
}

const items = (deal: number) => sql(`SELECT COUNT(*), IFNULL(SUM(amount), 0) FROM commission_item WHERE deal = ${deal};`).split('\t');

test('crm demo-trade：造 1 笔已平仓 + 1 笔持仓 → 门户看到持仓和余额 → 上级 IB 出佣金（IB 门户、后台都看得到）；再执行一次只多算新的那笔', async ({ page }) => {
  test.setTimeout(600_000);
  const anan = customer('anan');
  const ib = customer('ib-somchai');
  await portalLogin(page, anan.email);
  const [acc0] = await accounts(page);
  expect(acc0, 'Anan 灌数时开过 MT5 账号').toBeTruthy();
  const login = acc0.login;
  const positions0 = acc0.positions ?? 0;

  // ① 主流程：按客户号造
  const out = crm('demo-trade', anan.customerNo, '--lots', '0.10', '--profit', '12.34', '--hold-lots', '0.10');
  expect(out).toContain(`✓ 已在 MT5 模拟器里给客户 ${anan.customerNo}（MT5 登录号 ${login}）造好成交`);
  expect(out).toMatch(/盈亏 \+12\.34/);
  expect(out).toContain('这个客户有上级 IB');
  expect(out).not.toContain('密码');
  const deal1 = closedDeal(out);
  const simBalance = Number(out.match(/MT5 余额：([\d.]+)/)?.[1]);

  // 门户"账户"页：持仓多 1 笔（从 MT5 实时取）
  await expect.poll(async () => (await accounts(page)).find((a) => a.login === login)?.positions, { timeout: 30_000 }).toBe(positions0 + 1);
  await page.goto('/accounts');
  await expect(page.getByTestId(`acc-${login}`).getByTestId('acc-positions')).toHaveText(String(positions0 + 1));

  // 佣金：只有平仓那笔算，链上只有 Somchai 一层 → 1 条，0.10 手 × 5.00 = 0.50
  await expect.poll(() => items(deal1)[0], { timeout: 300_000, intervals: [5_000] }).toBe('1');
  expect(Number(items(deal1)[1])).toBeCloseTo(0.1 * LOT_RATE, 2);
  expect(sql(`SELECT COUNT(*) FROM commission_item WHERE login = ${login} AND deal > ${deal1};`), '持仓那笔（开仓）不算佣金').toBe('0');

  // IB 门户"佣金"页看得到这笔成交
  await page.context().clearCookies();
  await portalLogin(page, ib.email);
  // 每页只能 10 / 20 / 50 条（Paging.SIZES）；按成交时间倒序，刚造的在第一页
  const res = await page.request.get('/api/portal/ib/commissions?size=50');
  expect(res.status()).toBe(200);
  const mine: { items: { deal: string | number; amount: string }[] } = await res.json();
  const row = mine.items.find((r) => Number(r.deal) === deal1);
  expect(row, 'IB 门户佣金明细里有这笔').toBeTruthy();
  expect(Number(row?.amount)).toBeCloseTo(0.5, 2);
  await page.goto('/commission');
  await expect(page.getByRole('cell', { name: String(deal1), exact: true })).toBeVisible();

  // 后台：佣金明细按成交号查得到；"立即同步"后余额和模拟器一致
  await page.context().clearCookies();
  await adminLogin(page);
  const admRes = await page.request.get(`/api/admin/commission/items?deal=${deal1}`);
  expect(admRes.status()).toBe(200);
  const adm: { items: { deal: number; ibNo: string; amount: string }[] } = await admRes.json();
  expect(adm.items.map((r) => [r.ibNo, Number(r.amount)])).toEqual([[ib.customerNo, 0.5]]);
  await page.goto('/admin/commission');
  await page.getByLabel('MT5 成交号', { exact: true }).fill(String(deal1));
  await page.getByLabel('MT5 成交号', { exact: true }).press('Enter');
  await expect(page.getByRole('cell', { name: String(deal1), exact: true })).toBeVisible();
  expect((await page.request.post('/api/admin/mt/sync', { data: {} })).status()).toBe(200);
  await expect.poll(() => Number(sql(`SELECT balance FROM mt_account WHERE login = ${login};`)), { timeout: 60_000 }).toBeCloseTo(simBalance, 2);

  // ② 再执行一次（按登录号、亏 5、不留持仓）：新成交号；新的那笔算一次，旧的那笔不重复算
  const out2 = crm('demo-trade', String(login), '--lots', '0.20', '--profit', '-5', '--hold-lots', '0');
  expect(out2).toContain('持仓：没留');
  const deal2 = closedDeal(out2);
  expect(deal2).toBeGreaterThan(deal1);
  await expect.poll(() => items(deal2)[0], { timeout: 300_000, intervals: [5_000] }).toBe('1');
  expect(Number(items(deal2)[1])).toBeCloseTo(0.2 * LOT_RATE, 2);
  expect(items(deal1)[0], '旧成交还是 1 条').toBe('1');
  expect(sql(`SELECT COUNT(*) FROM (SELECT deal FROM commission_item WHERE login = ${login} GROUP BY deal, ib_id HAVING COUNT(*) > 1) x;`), '这个账号没有一笔成交被算两次').toBe('0');
});

test('crm demo-trade 意外情况：客户不存在 / 没有 MT5 账号 / 亏损超过余额 / 保证金不够 / 参数不对 → 中文提示、退出码不为 0、模拟器里不多成交', async ({ page }) => {
  const anan = customer('anan');
  await portalLogin(page, anan.email);
  const [before] = await accounts(page);
  const deals = () => sql(`SELECT COUNT(*) FROM deal_copy WHERE login = ${before.login};`);

  for (const [args, code, text] of [
    [['C00000000000'], 1, '✗ 没有客户 C00000000000'],
    [[customer('dara').customerNo], 1, '还没有 MT5 账号'],
    [['999999999'], 1, '✗ crm 里没有 MT5 登录号 999999999'],
    [[anan.customerNo, '--lots', '1', '--profit', '-9000'], 1, '超过账户余额'], // 灌数时划进 MT5 的最多 6,000
    [[anan.customerNo, '--lots', '0.01', '--profit', '-2000'], 1, '平仓价会小于等于 0'],
    [[anan.customerNo, '--lots', '100'], 1, '保证金不够开'],
    [[anan.customerNo, '--lots', '0'], 2, '--lots 平仓那笔的手数要在 0.01～100 之间'],
    [[anan.customerNo, '--profit', 'abc'], 2, '--profit 平仓盈亏要是金额'],
    [['不是客户号'], 2, '客户号是 C 开头的 12 位'],
  ] as const) {
    const r = crmStatus('demo-trade', ...args);
    expect(r.status, `${args.join(' ')}：${r.stdout}`).toBe(code);
    expect(r.stdout).toContain(text);
    expect(r.stdout).not.toContain('✓');
  }
  // 拒掉的都没在模拟器里留成交：持仓数、净值不变；等过一轮算佣（15 秒）后 crm 也没拉到新成交
  const n = deals();
  const [after] = await accounts(page);
  expect(after.positions).toBe(before.positions);
  expect(after.equity).toBe(before.equity);
  await page.waitForTimeout(20_000);
  expect(deals()).toBe(n);
});
