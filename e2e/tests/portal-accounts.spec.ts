import { chooseOption, dropdownOption, expect, type Page, sendRegisterCode, shownDialog, shownSelectDropdown, test } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 第 2 批门户交易账号页（Amos 第 2 批要亲手走的路径）：C 的推广链接注册（真界面）→ 提交 KYC、后台通过（接口造数据，整条真界面另有 portal-kyc-ui）
// → 首页 MT5 卡片"去开户" → 交易账号页开 STANDARD 1:100（真经 Nginx → crm-app → mt-gateway → mt5-sim）拿到登录号 → 设主密码
// → 档内改杠杆 1:200 → 改只读密码。到模拟器按登录号核对组、杠杆、两个密码；库里核对账号上级 = C（account_attr_log，第 5 批 B5-2 起替代 ib_account_owner）。
// 再在 390 / 1280 / 1440 宽、亮 / 暗下量交易账号页和改密码弹窗的排版和对比度。请求里有 MT5 密码，不留 trace。
test.use({ trace: 'off' });
test.setTimeout(180_000);

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const PASSWORD = 'Portal-acc-pass-9';
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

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

/** 直接问模拟器（不经网关）：同一个 Web API，回 { retcode, answer } */
async function simCall(command: string, params: Record<string, string | number>) {
  const qs = new URLSearchParams(Object.entries(params).map(([k, v]) => [k, String(v)]));
  const res = await fetch(`${SIM}/api/${command}?${qs}`, { signal: AbortSignal.timeout(5000) });
  expect(res.status, `${command} HTTP`).toBe(200);
  return (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
}

/** 造 IB C：经接口注册一个客户，再插 ib_node（推广码 IB + 8 位大写十六进制）；返回推广码和 ib_node.id */
async function seedIb(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright']): Promise<{ promo: string; ibId: string }> {
  const req = await playwright.request.newContext();
  const email = `acc-ib-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const promo = `IB${randomBytes(4).toString('hex').toUpperCase()}`;
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET name = 'C 测试IB' WHERE ${cond};`);
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) SELECT id, NULL, 1, ${q(promo)}, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`);
  return { promo, ibId: sql(`SELECT id FROM ib_node WHERE promo_code = ${q(promo)};`) };
}

/** 指定大小的"JPEG"：开头是 JPEG 的魔数，后面随机字节（crm-app 只按开头判类型） */
function jpeg(size: number): Buffer {
  const b = randomBytes(size);
  b[0] = 0xff;
  b[1] = 0xd8;
  b[2] = 0xff;
  b[3] = 0xe0;
  return b;
}

/** 用浏览器的会话（page.request 和页面共用 Cookie）交一份全套 KYC，再由客服经接口领取、通过 */
async function kycApproved(page: Page, playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], email: string) {
  const sub = await page.request.post('/api/portal/kyc', {
    timeout: 60_000,
    multipart: {
      docType: 'ID_CARD',
      docNo: `ACC${randomBytes(5).toString('hex').toUpperCase()}`,
      expiry: '2035-12-31',
      birthDate: '1990-01-01',
      country: 'TH',
      nationality: 'TH',
      fullName: 'Budi Account',
      address: '1 Test Road, Bangkok',
      phone: '+66812345678',
      terms: 'v1',
      risk: 'v1',
      front: { name: 'front.jpg', mimeType: 'image/jpeg', buffer: jpeg(4000) },
      back: { name: 'back.jpg', mimeType: 'image/jpeg', buffer: jpeg(4000) },
      selfie: { name: 'selfie.jpg', mimeType: 'image/jpeg', buffer: jpeg(8000) },
      addressProof: { name: 'addr.jpg', mimeType: 'image/jpeg', buffer: jpeg(8000) },
    },
  });
  expect(sub.status(), await sub.text()).toBe(200);
  const app = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE c.email_lc = ${q(email)};`);
  const approval = sql(`SELECT id FROM approval WHERE type = 'KYC' AND ref_id = '${app}';`);
  const staff = seedStaff('E2E 开户审核', 'cs');
  const admin = await playwright.request.newContext();
  const step = await admin.post('/api/admin/auth/login', { data: { email: staff.email, password: E2E_PASSWORD } });
  expect(step.status(), await step.text()).toBe(200);
  const t = await admin.post('/api/admin/auth/totp', { data: { ticket: (await step.json()).ticket, code: totp(staff.secret) } });
  expect(t.status(), await t.text()).toBe(200);
  expect((await admin.post(`/api/admin/approvals/${approval}/claim`)).status()).toBe(200);
  const ok = await admin.post(`/api/admin/approvals/${approval}/approve`);
  expect(ok.status(), await ok.text()).toBe(200);
  await admin.dispose();
  expect(sql(`SELECT status FROM customer WHERE email_lc = ${q(email)};`)).toBe('ACTIVE');
}

/** 改密码表单：填两次、点"设置密码" */
async function fillPassword(scope: import('@playwright/test').Locator, label: string, pw: string) {
  await scope.getByLabel(label, { exact: true }).fill(pw);
  await scope.getByLabel('再输一次', { exact: true }).fill(pw);
  await scope.getByTestId('pwd-submit').click();
}

test.beforeEach(() => resetRateLimits());

test('AC-03-03 门户开户主路径（真界面 + 真网关到模拟器）：C 的推广链接注册 → KYC 通过 → 首页去开户 → 开 STANDARD 1:100 拿到登录号、上级 C → 设主密码 → 档内改杠杆 1:200 → 改只读密码；交易账号页各宽度排版', async ({ page, playwright }) => {
  const { promo, ibId } = await seedIb(playwright);
  const email = `acc-${randomBytes(4).toString('hex')}@example.invalid`;

  // ① C 的推广链接 → 注册（真界面）
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`/r/${promo}`);
  await expect(page).toHaveURL(/\/register$/);
  await expect(page.getByLabel('推广码（选填）')).toHaveValue(promo);
  // crm-e2e-sendcode#1：推荐人条先稳定（打码名出来了）再填表，免得填的时候它在重新渲染
  await expect(page.getByTestId('referrer-bar')).toContainText('推荐人：C**');
  const country = page.getByRole('combobox', { name: '居住国家' });
  await country.click();
  await country.fill('泰国');
  await chooseOption(dropdownOption(await shownSelectDropdown(page), '泰国').first());
  await sendRegisterCode(page, email);
  await page.getByLabel('验证码').fill(await codeFor(email));
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD);
  await page.getByRole('button', { name: /^注\s?册$/ }).click();
  await expect(page).toHaveURL(/\/welcome$/);
  expect(sql(`SELECT n.id FROM customer c JOIN ib_node n ON n.customer_id = c.parent_ib_id WHERE c.email_lc = ${q(email)};`)).toBe(ibId);

  // ② 没认证时交易账号页只引导去认证
  await page.goto('/accounts');
  await expect(page.getByTestId('acc-need-kyc')).toContainText('认证通过后才能开户');

  // ③ KYC 提交 + 后台通过（接口）
  await kycApproved(page, playwright, email);

  // ④ 首页 MT5 卡片：已认证后给"去开户"（B16），点了到交易账号页
  await page.goto('/');
  await expect(page.getByTestId('home-mt5')).toContainText('还没有 MT5 账号');
  await expect(page.getByTestId('home-mt5')).not.toContainText('认证通过后可以开户');
  await page.getByTestId('home-mt5-go').click();
  await expect(page.getByRole('heading', { level: 1, name: 'MT5 交易账号' })).toBeVisible();

  // ⑤ 开户：类型 STANDARD（只有这一个可选，自动选中）、杠杆 1:100 → 开户成功，页面只给登录号
  await page.getByTestId('acc-open').click();
  const openDlg = await shownDialog(page);
  await expect(openDlg.getByText('标准账户', { exact: true })).toBeVisible();
  await openDlg.getByText('1:100', { exact: true }).click();
  await openDlg.getByTestId('open-submit').click();
  const loginText = (await page.getByTestId('acc-new-login').textContent({ timeout: 60_000 })) ?? '';
  const login = Number(loginText.trim());
  expect(login).toBeGreaterThan(0);
  await expect(page.getByTestId(`acc-${login}`)).toContainText('1:100');
  await expect(page.locator('body')).not.toContainText('real\\');
  const got = await simCall('user/get', { login });
  expect(got.retcode).toBe('0 Done');
  expect(got.answer?.Group).toBe('real\\standard');
  expect(got.answer?.Leverage).toBe(100);
  // 账号的上级 = C（第一段归属）
  expect(sql(`SELECT ib_id FROM account_attr_log WHERE login = ${login} AND effective_to_mt5_utc IS NULL;`)).toBe(ibId);
  await expect(page.getByTestId('open-orders')).toContainText('已开户');
  // 卡片上有服务器名（compose 默认 crm-mt5-sim）和开户时间
  await expect(page.getByTestId(`acc-${login}`).getByTestId('acc-server')).toHaveText('crm-mt5-sim');
  await expect(page.getByTestId(`acc-${login}`).getByTestId('acc-opened-at')).toHaveText(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$/);

  // AC-03-03 通知：客户收到开户站内信和邮件（只写登录号和服务器名，没有密码）；上级 C 收到站内信（打码名，不写登录号），没有邮件
  const cid = sql(`SELECT id FROM customer WHERE email_lc = ${q(email)};`);
  const ibCid = sql(`SELECT customer_id FROM ib_node WHERE id = ${ibId};`);
  expect(sql(`SELECT title_zh FROM customer_notice WHERE customer_id = ${cid} AND event = 'E-08';`)).toBe('MT5 账号已开通');
  expect(sql(`SELECT body_zh FROM customer_notice WHERE customer_id = ${cid} AND event = 'E-08';`)).toContain(`登录号：${login}，服务器：crm-mt5-sim`);
  const ibNote = sql(`SELECT body_zh FROM customer_notice WHERE customer_id = ${ibCid} AND event = 'E-08';`);
  expect(ibNote).toContain('你名下的客户');
  expect(ibNote).not.toContain(String(login));
  expect(ibNote).not.toContain('Budi Account');
  let openedMail = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => x.subject.includes('MT5 交易账号已开通'));
      openedMail = m ? `${m.subject}\n${m.text}` : '';
      return openedMail;
    }, { timeout: 30_000 })
    .not.toBe('');
  expect(openedMail).toContain(String(login));
  expect(openedMail).toContain('crm-mt5-sim');
  expect(openedMail).not.toMatch(/密码[:：]/);
  const ibEmail = sql(`SELECT email FROM customer WHERE id = ${ibCid};`);
  expect((await mailsTo(ibEmail)).filter((x) => x.subject.includes('MT5'))).toEqual([]);

  // ⑥ 开户成功卡片里设主密码 Abc12345（AC-03-03）：模拟器认新密码，页面不回显
  const done = page.getByTestId('acc-open-done');
  await fillPassword(done, '新的主密码', 'Abc12345');
  await expect(page.getByText(`MT5 ${login} 的主密码已修改，请用新密码登录 MT5`, { exact: true })).toBeVisible();
  await expect(page.getByTestId('acc-open-done')).toHaveCount(0);
  expect((await simCall('user/check_password', { login, type: 'main', password: 'Abc12345' })).retcode).toBe('0 Done');
  await expect(page.locator('body')).not.toContainText('Abc12345');
  // AC-03-03：客户收到"主密码已修改"站内信；站内信、发件箱、审计、假邮箱里都查不到这个密码
  expect(sql(`SELECT title_zh FROM customer_notice WHERE customer_id = ${cid} AND event = 'MT5_PASSWORD';`)).toBe('MT5 主密码已修改');
  const like = q('%Abc12345%');
  expect(sql(`SELECT COUNT(*) FROM customer_notice WHERE body_zh LIKE ${like} OR body_en LIKE ${like} OR title_zh LIKE ${like};`)).toBe('0');
  expect(sql(`SELECT COUNT(*) FROM mail_outbox WHERE body LIKE ${like} OR subject LIKE ${like};`)).toBe('0');
  expect(sql(`SELECT COUNT(*) FROM audit_log WHERE after_json LIKE ${like} OR extra_json LIKE ${like} OR before_json LIKE ${like};`)).toBe('0');
  expect((await mailsTo(email)).filter((m) => m.text.includes('Abc12345') || m.subject.includes('Abc12345'))).toEqual([]);

  // ⑦ 档内改杠杆 1:200：提示直接修改，提交后卡片显示 1:200，模拟器杠杆 200
  await page.getByTestId(`acc-${login}`).getByTestId('acc-lev-btn').click();
  const levDlg = await shownDialog(page);
  await levDlg.getByText('1:200', { exact: true }).click();
  await expect(levDlg.getByTestId('lev-mode')).toContainText('提交后直接修改');
  await levDlg.getByTestId('lev-submit').click();
  await expect(page.getByText('已提交，正在改成 1:200', { exact: true })).toBeVisible();
  await expect.poll(async () => (await simCall('user/get', { login })).answer?.Leverage, { timeout: 30_000 }).toBe(200);
  await page.getByTestId('acc-refresh').click();
  await expect(page.getByTestId(`acc-${login}`).getByTestId('acc-leverage')).toHaveText('1:200');
  await expect(page.getByTestId('lev-orders')).toContainText('已生效');
  expect(sql(`SELECT status FROM mt_leverage_order WHERE login = ${login};`)).toBe('DONE');

  // ⑧ 改只读密码：模拟器认新的只读密码，主密码不变
  await page.getByTestId(`acc-${login}`).getByTestId('acc-pwd-btn').click();
  const pwdDlg = await shownDialog(page);
  await pwdDlg.getByText('只读密码', { exact: true }).click();
  const inv = `Inv${randomBytes(3).toString('hex')}7`;
  await fillPassword(pwdDlg, '新的只读密码', inv);
  await expect(page.getByText(`MT5 ${login} 的只读密码已修改`, { exact: true })).toBeVisible();
  expect((await simCall('user/check_password', { login, type: 'investor', password: inv })).retcode).toBe('0 Done');
  expect((await simCall('user/check_password', { login, type: 'main', password: 'Abc12345' })).retcode).toBe('0 Done');

  // ⑨ 排版和对比度：交易账号页、首页（有账号）、改密码弹窗，390 / 1280 / 1440 × 亮 / 暗
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    for (const width of [390, 1280, 1440]) {
      await page.setViewportSize({ width, height: 900 });
      for (const path of ['/accounts', '/']) {
        await page.goto(path);
        await expect(page.locator('h1')).toBeVisible();
        if (path === '/accounts') await expect(page.getByTestId(`acc-${login}`)).toBeVisible();
        else await expect(page.getByTestId('home-mt5-go')).toBeVisible();
        await expectNoLayoutProblems(page, `${path} ${width} ${theme}`);
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `${path} ${width} 横滑`).toBe(true);
      }
      await page.goto('/accounts');
      await expect(page.getByTestId(`acc-${login}`)).toBeVisible();
      await headerFits(page, `${width} ${theme} 中文`);
      // 手机宽度：导航在底部标签栏（照原型），顶栏不放导航；宽屏相反
      await expect(page.getByTestId('tabbar')).toBeVisible({ visible: width <= 760 });
      await expect(page.locator('.ptop .pnav')).toBeVisible({ visible: width > 760 });
      await page.getByTestId(`acc-${login}`).getByTestId('acc-pwd-btn').click();
      const pwdDialog = await shownDialog(page);
      await expectNoLayoutProblems(page, `改密码弹窗 ${width} ${theme}`, { scope: pwdDialog });
    }
  }
  // 英文界面：导航四项最长（Verification、Accounts），390 宽时顶栏不能压住 LOGO、不能把语言按钮挤出屏幕
  await page.emulateMedia({ colorScheme: 'light' });
  await page.evaluate(() => localStorage.setItem('crm-portal-lang', 'en'));
  for (const width of [390, 1280]) {
    await page.setViewportSize({ width, height: 900 });
    await page.goto('/accounts');
    await expect(page.getByRole('heading', { level: 1, name: 'MT5 trading accounts' })).toBeVisible();
    await headerFits(page, `${width} English`);
    await expectNoLayoutProblems(page, `/accounts ${width} English`);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `/accounts ${width} English 横滑`).toBe(true);
  }
});

/**
 * 顶栏 + 底部标签栏：LOGO、每个导航项、时区标记、语言按钮都完整在屏幕里，两两不重叠（body 有 overflow-x:hidden，横滑检查看不出顶栏被挤出去）。
 * 导航项宽屏在顶栏（.pnav），手机宽度（≤ 760px）在底部标签栏（.tabbar，照原型），只量看得见的那一组；五个导航项必须都看得见（第 3 批 B3-1 加入金）。
 */
async function headerFits(page: Page, label: string) {
  await expect(page.getByTestId('server-tz')).toBeVisible();
  // 导航要等 /api/portal/auth/me 回来（登录后才渲染），时区标记等的是 /api/ping，两者先后不定：先等要量的导航到齐再量（#114 e2e 红）
  await expect(page.locator('.ptop .pnav a:visible, .tabbar a:visible'), `${label}：导航到齐`).toHaveCount(5);
  // 量的每一段都要等到（scripts/check-e2e-measure.mjs）：LOGO、时区标记、语言按钮各一个
  await expect(page.locator('.ptop .lg, .ptop .server-tz, .ptop > .ant-btn'), `${label}：LOGO、时区、语言按钮`).toHaveCount(3);
  const boxes = await page.evaluate(() =>
    [...document.querySelectorAll('.ptop .lg, .ptop .pnav a, .ptop .server-tz, .ptop > .ant-btn, .tabbar a')]
      .map((el) => {
        const r = el.getBoundingClientRect();
        return { t: (el.textContent ?? '').trim(), nav: el.matches('.pnav a, .tabbar a'), l: r.left, r: r.right, top: r.top, b: r.bottom, w: window.innerWidth, h: window.innerHeight, shown: r.width > 0 && r.height > 0 };
      })
      .filter((x) => x.shown),
  );
  expect(boxes.length, label).toBeGreaterThanOrEqual(7);
  expect(boxes.filter((x) => x.nav).length, `${label}：看得见的导航项`).toBe(5);
  for (const x of boxes) {
    expect(x.l >= 0 && x.r <= x.w + 0.5, `${label}：顶栏「${x.t}」超出屏幕（${x.l}～${x.r} / ${x.w}）`).toBe(true);
    expect(x.top >= 0 && x.b <= x.h + 0.5, `${label}：「${x.t}」超出屏幕上下（${x.top}～${x.b} / ${x.h}）`).toBe(true);
  }
  for (let i = 0; i < boxes.length; i++)
    for (let j = i + 1; j < boxes.length; j++) {
      const a = boxes[i];
      const b = boxes[j];
      const overlap = a.l < b.r - 0.5 && b.l < a.r - 0.5 && a.top < b.b - 0.5 && b.top < a.b - 0.5;
      expect(overlap, `${label}：顶栏「${a.t}」和「${b.t}」重叠`).toBe(false);
    }
}
