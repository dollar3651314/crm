import { expect, test } from '../support/fixtures';
import { sql, wipeSimState } from '../support/backend';
import { adminLogin, crm, crmStatus, crmStatusCi, customer, q } from './demo-support';

// mt5-sim 数据卷丢了以后补回来（crm-demo-env-review#4 🔴1，也补上 🟡2 说的"sim-restore 真机路径没有 e2e"）：
// 测试服 2026-12-29 08:46 丢过一次数据，模拟器从成交号 1 重新数；只补账号不接成交号的话，新成交会重用 crm deal_copy 里已有的号，
// crm 当成"已入过"静默跳过、上级 IB 不出佣金，余额却对得上，没有任何提示。
// 前提：前面几步已经灌好演示数据、造过成交（demo-seed / demo-trade / demo-persist）。
// 主流程：记下 crm 见过的最大成交号 → 删掉模拟器的状态文件、重启（= 卷丢了）→ crm sim-restore 列出缺的账号和"成交号从头数了"、demo-seed 拦住 →
// sim-restore --confirm 补账号、接上成交号 → 再查是齐的 → demo-trade 的成交号都在旧号之上 → 上级 IB 的佣金出来。
// crm-sim-restore-topup#1：TopUP 模拟器的客户登记同样从空开始（测试服 compose.yml 没有 crm-mt5-sim 卷时每次换版本都这样），crm 库里有地址、门户不再找 TopUP 要，
// topup-sim deposit 对老客户全报"还没在门户的入金页取过地址"；禁用客户连门户都登不进。sim-restore 按 crm 库的入金地址补登记（禁用客户也补）→ 入金成功。

const LOT_RATE = 5; // 演示返佣方案一级 IB 每手 5.00（mt5-sim DemoSeeder.ibApply）

test('卷丢了 → crm sim-restore 补账号、接上成交号 → demo-trade 成交号不撞 → 上级 IB 出佣金', async ({ browser }) => {
  test.setTimeout(600_000);
  const anan = customer('anan');
  const accountsInCrm = Number(sql('SELECT COUNT(*) FROM mt_account;'));
  const floor = Number(sql('SELECT GREATEST(IFNULL((SELECT MAX(deal) FROM deal_copy), 0), IFNULL((SELECT MAX(position_id) FROM deal_copy), 0));'));
  expect(floor, '前面几步造过成交、crm 拉进了 deal_copy').toBeGreaterThan(4);
  const addressesInCrm = Number(sql('SELECT COUNT(*) FROM deposit_address;'));
  expect(addressesInCrm, '前面灌数时演示客户都在 TRC20 取过地址').toBeGreaterThan(1);
  // 禁用一位有入金地址、和 IB 关系无关的演示客户（不是 anan、不是谁的上级、自己也没有上级），核对禁用客户也补登记、也能入金；测完解禁。
  // 禁用、解禁走后台接口（客户详情的"禁用 / 解禁"，KH-12，和后台点按钮同一条路：记审计、踢掉客户的会话），不直接改库（crm-sim-restore-topup-review#1 🟡5）
  const off = sql(
    `SELECT c.customer_no FROM customer c WHERE c.status = 'ACTIVE' AND c.customer_no <> ${q(anan.customerNo)} AND c.parent_ib_id IS NULL` +
      ' AND EXISTS (SELECT 1 FROM deposit_address d WHERE d.customer_id = c.id) AND NOT EXISTS (SELECT 1 FROM customer x WHERE x.parent_ib_id = c.id)' +
      ' ORDER BY c.customer_no LIMIT 1;',
  );
  expect(off, '演示客户里要有一位能拿来禁用的').toMatch(/^[A-Za-z0-9]+$/);
  const offAddr = sql(`SELECT d.address FROM deposit_address d JOIN customer c ON c.id = d.customer_id WHERE c.customer_no = ${q(off)} AND d.chain = 'TRC20';`);
  expect(offAddr).toMatch(/^T[1-9A-HJ-NP-Za-km-z]{33}$/);

  const offId = Number(sql(`SELECT id FROM customer WHERE customer_no = ${q(off)};`));
  const admin = await browser.newPage();
  await adminLogin(admin);
  const disabled = await admin.request.post(`/api/admin/customers/${offId}/disable`, { data: { reason: 'e2e：核对禁用客户也补 TopUP 登记、也能入金' } });
  expect(disabled.status(), await disabled.text()).toBe(200);
  expect(sql(`SELECT status FROM customer WHERE id = ${offId};`)).toBe('DISABLED');
  let enableResult = '';
  try {
    // ① 卷丢了：模拟器从空的开始
    wipeSimState();
    await expect.poll(() => crmStatus('sim-restore').status, { timeout: 90_000, intervals: [2_000] }).toBe(2);
    const plan = crmStatus('sim-restore');
    expect(plan.stdout).toContain(`模拟器里少了 crm 有的 ${accountsInCrm} 个 MT5 账号`);
    expect(plan.stdout).toMatch(/模拟器的成交号从头数了（crm 已经见过的最大成交号 \/ 持仓号是 \d+）/);
    expect(plan.stdout).toContain(`TopUP 模拟器里少了 ${addressesInCrm} 条客户登记（crm 库里有入金地址的一共 ${addressesInCrm} 条`);
    expect(plan.stdout, '禁用的客户也列出来').toContain(`  ${off}  TRC20  ${offAddr}`);
    // 补之前：老客户入金被模拟器拒（这就是要修的问题），crm 不多入金单
    const anansDeposits = () => sql(`SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id = f.customer_id WHERE f.provider = 'TOPUP' AND c.customer_no = ${q(anan.customerNo)};`);
    const depositsBefore = anansDeposits();
    const refused = crmStatus('topup-sim', 'deposit', anan.customerNo, '10');
    expect(refused.status, refused.stdout).toBe(1);
    expect(refused.stdout).toContain('还没在门户的入金页取过地址');
    expect(anansDeposits(), '被拒的入金不留单').toBe(depositsBefore);
    // demo-seed 灌之前也拦住（不要演示管理员令牌、不开始灌）；执行人核对按 CI 放行，同 scripts/demo-seed-ci.sh
    const seed = crmStatusCi('demo-seed', '--operator', 'CI', '--confirm');
    expect(seed.status, seed.stdout).toBe(1);
    expect(seed.stdout).toContain('✗ 没有灌：MT5 模拟器里少了 crm 有的');
    expect(seed.stdout).not.toContain('✓');

    // ② 补回来：账号 + 成交号一起
    const done = crm('sim-restore', '--confirm');
    expect(done).toContain(`✓ 已补回 ${accountsInCrm} 个账号`);
    expect(done).toContain(`✓ 已补登记 ${addressesInCrm} 条 TopUP 客户入金地址（已经有的 0 条没动）`);
    const next = Number(done.match(/✓ 成交号接上了：模拟器下一笔成交号从 (\d+) 起（crm 见过的最大是 (\d+)）/)?.[1]);
    expect(next).toBeGreaterThan(floor);
    const again = crm('sim-restore');
    expect(again).toContain(`✓ 模拟器里账号是齐的（crm 有 ${accountsInCrm} 个 MT5 账号，模拟器里都有），成交号也接得上`);
    expect(again, '重复执行：都登记上了（含禁用客户），不再补').toContain(`✓ TopUP 模拟器里客户登记是齐的（crm 有 ${addressesInCrm} 条入金地址，模拟器里都有）`);
    // 补上以后老客户入金成功：crm 收下、入金单一张、金额对
    const paid = crm('topup-sim', 'deposit', anan.customerNo, '10');
    expect(paid).toContain('✓ 已发到账回调，crm-app 收下了');
    const evt = paid.match(/事件号 (evt_[A-Za-z0-9]+)/)?.[1];
    expect(evt, paid).toBeTruthy();
    expect(sql(`SELECT CONCAT(f.amount, ' ', c.customer_no) FROM fund_tx f JOIN customer c ON c.id = f.customer_id WHERE f.provider = 'TOPUP' AND f.provider_event_id = ${q(evt ?? '')};`))
      .toBe(`10.00 ${anan.customerNo}`);
    expect(Number(anansDeposits()), '只多一张入金单').toBe(Number(depositsBefore) + 1);
    // 禁用的客户补登记以后也能入金（crm-sim-restore-topup-review#1 🟡4）：crm 收下、入金单记在这位客户名下；禁用客户不发站内信（TZ-7）
    expect(sql(`SELECT status FROM customer WHERE id = ${offId};`), '入金时还是禁用的').toBe('DISABLED');
    const offNotices = () => sql(`SELECT COUNT(*) FROM customer_notice WHERE customer_id = ${offId};`);
    const offNoticesBefore = offNotices();
    const offPaid = crm('topup-sim', 'deposit', off, '12');
    expect(offPaid).toContain('✓ 已发到账回调，crm-app 收下了');
    const offEvt = offPaid.match(/事件号 (evt_[A-Za-z0-9]+)/)?.[1];
    expect(offEvt, offPaid).toBeTruthy();
    expect(sql(`SELECT CONCAT(f.amount, ' ', f.customer_id) FROM fund_tx f WHERE f.provider = 'TOPUP' AND f.provider_event_id = ${q(offEvt ?? '')};`)).toBe(`12.00 ${offId}`);
    expect(offNotices(), '禁用客户不发站内信').toBe(offNoticesBefore);
  } finally {
    // 解禁的结果先记下、出了 finally 再断言：不盖住上面的原始错误；后台页面无论如何都关掉（crm-sim-restore-topup-review#2 🟡3）
    try {
      const res = await admin.request.post(`/api/admin/customers/${offId}/enable`, { data: { reason: 'e2e：测完解禁' } });
      enableResult = `${res.status()} ${await res.text()}`;
    } finally {
      await admin.close();
    }
  }
  expect(enableResult, '测完解禁').toMatch(/^200 /);
  expect(sql(`SELECT status FROM customer WHERE id = ${offId};`), '解禁后回到已认证').toBe('ACTIVE');
  // crm-sim-restore-escape#1：补回去的组名和 crm 库里的一字不差。演示组名带反斜杠（real\standard，mt5-sim application.yml），
  // 工具以前用 mysql -B 读、没带 -r，发过去的是 real\\standard，模拟器把它当新组建了、照样补上，上面按登录号核"齐的"抓不到
  const rows = sql('SELECT login FROM mt_account ORDER BY login;').split('\n').filter(Boolean);
  expect(rows.length).toBe(accountsInCrm);
  let withBackslash = 0;
  for (const login of rows) {
    const res = await fetch(`http://127.0.0.1:8095/api/user/get?login=${login}`);
    expect(res.status, `模拟器查 ${login}`).toBe(200);
    const group = String(((await res.json()) as { answer?: { Group?: string } }).answer?.Group ?? '');
    expect(sql(`SELECT COUNT(*) FROM mt_account WHERE login = ${login} AND group_name = ${q(group)};`), `${login} 补回去的组 ${group} 和 crm 库里的一样`).toBe('1');
    if (group.includes('\\')) withBackslash++;
  }
  expect(withBackslash, '演示账号的组名带反斜杠（这条核对才有意义）').toBeGreaterThan(0);

  // ③ 造成交：开仓、平仓、持仓的号都在 crm 见过的号之上；上级 IB 出佣金（0.10 手 × 5.00）
  const out = crm('demo-trade', anan.customerNo, '--lots', '0.10', '--profit', '3.00', '--hold-lots', '0');
  const m = out.match(/已平仓：.*（成交号 (\d+)、(\d+)）/);
  expect(m, out).toBeTruthy();
  const [dealIn, dealOut] = [Number(m?.[1]), Number(m?.[2])];
  expect(dealIn).toBeGreaterThan(floor);
  expect(dealOut).toBeGreaterThan(floor);
  await expect
    .poll(() => sql(`SELECT COUNT(*) FROM commission_item WHERE deal = ${dealOut};`), { timeout: 300_000, intervals: [5_000] })
    .toBe('1');
  expect(Number(sql(`SELECT amount FROM commission_item WHERE deal = ${dealOut};`))).toBeCloseTo(0.1 * LOT_RATE, 2);
  expect(sql(`SELECT login FROM deal_copy WHERE deal = ${dealOut};`), 'crm 入的是这笔新成交（不是旧号上的别的成交）').toBe(sql(`SELECT login FROM mt_account a JOIN customer c ON c.id = a.customer_id WHERE c.customer_no = '${anan.customerNo}' ORDER BY a.login LIMIT 1;`));
});
