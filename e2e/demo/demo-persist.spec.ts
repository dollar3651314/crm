import { expect, test } from '../support/fixtures';
import { containerState, restartService, sql } from '../support/backend';
import { adminLogin, crm, crmStatus, customer, portalLogin } from './demo-support';

// 模拟器状态落盘（crm-demo-env#5）：测试服每次换版本 mt5-sim 都会重启，以前它的账号、余额、持仓、成交、假邮件、TopUP 记录全在内存里，
// 一重启就和 crm 对不上（Amos 2026-12-29 遇到：同步拉到 0 个账号）。现在 deploy/compose.yml 给它挂命名卷 crm-mt5-sim、每秒有改动就原子写 /data/state.json。
// 前提：前面两步已经灌好演示数据（demo-seed.spec.ts）、造过成交和持仓（demo-trade.spec.ts）。
// 主流程：记下重启前的样子 → 重启 mt5-sim → 账号齐（crm sim-restore 说齐的）、余额 / 持仓 / 成交 / 假邮件 / TopUP 记录都和重启前一样 →
// 后台"立即同步"拉到全部账号、不出差异、crm 里的余额不变 → 门户划转、改杠杆照常。

type Account = { login: number; balance: string | number; positions: number | null; liveAt?: string | null };

const mirror = () => sql('SELECT login, balance, credit, leverage FROM mt_account ORDER BY login;');

test('mt5-sim 重启后数据还在：账号、余额、持仓、成交、假邮件、TopUP 记录 → 同步不报差异 → 门户划转、改杠杆照常', async ({ page, browser, baseURL }) => {
  test.setTimeout(300_000);
  const anan = customer('anan');
  const ploy = customer('ploy');
  // 后台用另一个浏览器上下文：重启前后各点一次"立即同步"，中间不用重新登录（2FA 码同一个 30 秒里不能重用）
  const adminCtx = await browser.newContext({ baseURL });
  const admin = await adminCtx.newPage();
  await adminLogin(admin);
  const syncNow = async () => {
    const started = await admin.request.post('/api/admin/mt/sync');
    expect(started.status(), await started.text()).toBe(200);
    const run = (await started.json()).run as number;
    await expect.poll(() => sql(`SELECT result FROM mt_sync_run WHERE id = ${run};`), { timeout: 60_000 }).toBe('OK');
    return run;
  };

  // ① 重启前：先同步一次，让 crm 镜像 = 模拟器（前一步 demo-trade 最后造的成交还没同步进镜像），记下镜像、假邮件、TopUP 状态、门户账户
  expect(crm('sim-restore')).toContain('✓ 模拟器里账号是齐的');
  const accountsInCrm = Number(sql('SELECT COUNT(*) FROM mt_account;'));
  expect(accountsInCrm).toBeGreaterThan(10);
  const run0 = await syncNow();
  expect(Number(sql(`SELECT accounts FROM mt_sync_run WHERE id = ${run0};`))).toBe(accountsInCrm);
  const mirrorBefore = mirror();
  const mailsBefore = crm('sim-mails', anan.email);
  expect(mailsBefore).toMatch(/验证码 \d{6}/);
  const topupBefore = crm('topup-sim', 'status');
  expect(topupBefore).toMatch(/到账 [1-9]\d* 笔、打款 [1-9]\d* 笔/);
  await portalLogin(page, anan.email);
  const anan0: Account[] = (await (await page.request.get('/api/portal/accounts')).json()).accounts;
  expect(anan0.some((a) => (a.positions ?? 0) > 0), '前一步 demo-trade 留了持仓').toBe(true);

  // ② 重启 mt5-sim（换版本时 crm update 也是停掉旧容器、起新容器，卷不变）
  // 重启时刻按数据库的钟（和 crm-app 取实时数记的 liveAt 同一台机器的钟），③ 只认这之后从 MT5 取的实时数
  const restartedAtMs = Number(sql('SELECT ROUND(UNIX_TIMESTAMP(NOW(3)) * 1000);'));
  restartService('mt5-sim');
  await expect.poll(() => crmStatus('sim-restore').status, { timeout: 90_000, intervals: [2_000] }).toBe(0);
  expect(containerState('mt5-sim').running).toBe(true);

  // ③ 模拟器里的都还在：账号齐、假邮件、TopUP 记录和重启前一样；门户看到的余额、持仓（实时从 MT5 取）一样
  expect(crm('sim-restore')).toContain(`✓ 模拟器里账号是齐的（crm 有 ${accountsInCrm} 个 MT5 账号`);
  expect(crm('sim-mails', anan.email)).toBe(mailsBefore);
  expect(crm('topup-sim', 'status')).toBe(topupBefore);
  // 网关和模拟器的会话随重启断了要重连（网关每 60 秒探一次 MT5、断开时重新握手）、门户实时数缓存 10 秒：
  // 只认重启之后才从 MT5 取到的实时数（liveAt 晚于重启时刻）——#224 的 e2e-demo 红过一次：重启前 0.1 秒取的实时数还在 10 秒缓存里，
  // 这里一下就"相等"放行，紧接着 ④ 的同步撞上网关还没重连（group/get REFUSED → 同步 FAILED）。等到重启后的实时数取得到，网关就重连上了
  const view = (xs: Account[]) => xs.map((a) => [a.login, Number(a.balance), a.positions]);
  // 重启前有实时数的账号（正常账号）都要有重启后的；停用的账号本来就不取实时数
  const hadLive = new Set(anan0.filter((a) => a.liveAt).map((a) => a.login));
  expect(hadLive.size, '重启前门户取到过 MT5 实时数').toBeGreaterThan(0);
  const fresh = (xs: Account[]) => xs.every((a) => !hadLive.has(a.login) || (!!a.liveAt && Date.parse(`${a.liveAt}Z`) > restartedAtMs));
  await expect
    .poll(async () => {
      const xs: Account[] = (await (await page.request.get('/api/portal/accounts')).json()).accounts;
      return fresh(xs) ? view(xs) : 'MT5 实时数还是重启前的（或取不到）';
    }, { timeout: 120_000, intervals: [2_000] })
    .toEqual(view(anan0));

  // ④ 重启后后台"立即同步"：拉到全部账号、结果 OK、不出"crm 有 MT5 没有 / MT5 有 crm 没有"的差异，crm 镜像（= 模拟器的余额、信用、杠杆）和重启前一样
  const lastChange = Number(sql('SELECT IFNULL(MAX(id), 0) FROM mt_change;'));
  const run = await syncNow();
  expect(Number(sql(`SELECT accounts FROM mt_sync_run WHERE id = ${run};`)), '同步拉到的账号数 = crm 里的').toBe(accountsInCrm);
  expect(sql(`SELECT COUNT(*) FROM mt_change WHERE id > ${lastChange} AND source = 'RECON';`), '不出差异').toBe('0');
  expect(mirror(), '模拟器里的余额、信用、杠杆和重启前一样').toBe(mirrorBefore);
  await adminCtx.close();

  // ⑤ 门户划转（钱包 → MT5）、改杠杆照常
  await page.context().clearCookies();
  await portalLogin(page, ploy.email);
  const [acc] = (await (await page.request.get('/api/portal/accounts')).json()).accounts as Account[];
  const requestId = `persist-${Date.now()}`;
  const tr = await page.request.post('/api/portal/transfers/wallet-to-mt5', { data: { login: acc.login, amount: '10.00', requestId } });
  expect(tr.status(), await tr.text()).toBe(200);
  // 门户的余额列要等下一次账号同步（项目索引第 9 节第 9 条），这里看资金单：模拟器收了这笔入金（balance 接口成功）才会 DONE
  await expect
    .poll(() => sql(`SELECT status FROM fund_tx WHERE type = 'WALLET_TO_MT5' AND request_id = '${requestId}';`), { timeout: 30_000 })
    .toBe('DONE');

  const [lev, tiers] = sql(`SELECT a.leverage, t.leverage_tiers FROM mt_account a JOIN mt_account_type t ON t.code = a.account_type_code WHERE a.login = ${acc.login};`).split('\t');
  const to = tiers.split(',').map((x) => Number(x.trim())).find((x) => x > 0 && x !== Number(lev));
  expect(to, `账户类型的杠杆档位里有别的档（现在 1:${lev}，档位 ${tiers}）`).toBeTruthy();
  const ap = await page.request.post('/api/portal/leverage', { data: { login: acc.login, leverage: to, reason: '' } });
  expect(ap.status(), await ap.text()).toBe(200);
  // 门户只回前后杠杆和状态（不回单号）：档位内直接改是 PROCESSING
  expect((await ap.json()).status, '档位内直接改、不走审批').toBe('PROCESSING');
  await expect
    .poll(() => sql(`SELECT status FROM mt_leverage_order WHERE login = ${acc.login} AND to_leverage = ${to} ORDER BY id DESC LIMIT 1;`), { timeout: 30_000 })
    .toBe('DONE');
  // MT5（模拟器）回了成功才是 DONE，crm 镜像同时改成新杠杆
  await expect.poll(() => sql(`SELECT leverage FROM mt_account WHERE login = ${acc.login};`), { timeout: 30_000 }).toBe(String(to));
});
