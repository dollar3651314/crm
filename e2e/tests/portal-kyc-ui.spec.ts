import { dropdownOption, expect, shownDialog, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { pdf, png } from '../support/kycFiles';
import { randomBytes } from 'node:crypto';

// 第 2 批 F2：整条主流程的验收用例（AC-02-01 / AC-02-02）。全程走真界面、经 Nginx：
// 门户注册 → 退出再登录 → 门户填资料、勾协议、传证件、提交（390 宽）→ 后台 K1 领取、点开自拍、按项驳回自拍
// → 门户只补自拍 → 后台领取、通过 → 门户认证页"已认证"、首页不再提示去认证、"我的"认证状态已认证。
// 测试数据只用 example.invalid / example.test 的邮箱；密码只在测试里用。
test.setTimeout(180_000);
test.use({ trace: 'off' }); // 证件文件不留 trace

const PASSWORD = 'Portal-f2-pass-9';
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

async function pick(page: Page, label: string, name: string) {
  const sel = page.getByRole('combobox', { name: label });
  await sel.click();
  await sel.fill(name);
  await dropdownOption(await shownSelectDropdown(page), name).first().click();
}

async function adminLogin(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

/** 后台：打开这张审批单、领取 */
async function openAndClaim(admin: Page, approvalNo: string) {
  await admin.goto('/admin/approvals?tab=all');
  await admin.getByRole('link', { name: approvalNo, exact: true }).click();
  await expect(admin.getByTestId('kyc-block')).toBeVisible();
  await admin.getByRole('button', { name: '领取这张单' }).click();
  await expect(admin.getByTestId('claim-until')).toBeVisible();
}

const next = (page: Page) => page.getByRole('button', { name: '下一步' }).click();

test.beforeEach(() => resetRateLimits());

test('AC-02-01 AC-02-02 整条主流程（真界面）：注册 → 登录 → 提交证件 → 后台驳回自拍 → 只补自拍 → 后台通过 → 门户已认证', async ({ page, browser }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const k1 = seedStaff('E2E 审核K1', 'cs');
  const email = `f2-${randomBytes(4).toString('hex')}@example.invalid`;
  const cond = `c.email_lc = ${q(email)}`;

  // ① 门户注册（选国家 → 发码 → 读假邮箱 → 填码、密码）
  await page.goto('/register');
  await pick(page, '居住国家', '泰国');
  await page.getByLabel('邮箱').fill(email);
  await page.getByRole('button', { name: '发送验证码' }).click();
  await page.getByLabel('验证码').fill(await codeFor(email));
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD);
  await page.getByRole('button', { name: /^注\s?册$/ }).click();
  await expect(page).toHaveURL(/\/welcome$/);

  // ② 退出再登录
  await page.getByRole('link', { name: '我的' }).click();
  await page.getByTestId('logout').click();
  await expect(page).toHaveURL(/\/login$/);
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(PASSWORD);
  await page.getByRole('button', { name: /^登\s?录$/ }).click();
  await expect(page.getByTestId('kyc-state')).toContainText('先完成身份认证');

  // ③ 去认证：资料 → 协议 → 证件（身份证 4 个位）→ 确认提交
  await page.getByTestId('go-kyc').click();
  await expect(page.getByTestId('step-profile')).toBeVisible();
  await page.getByLabel('姓名').fill('Rina Verify');
  await page.getByLabel('出生日期').fill('1990-01-01');
  await pick(page, '国籍', '泰国');
  await page.getByLabel('居住地址').fill('1 Test Road, Bangkok');
  await page.getByLabel('手机').fill('+66 812345678');
  const docNo = `F2${randomBytes(5).toString('hex').toUpperCase()}`;
  await page.getByLabel('证件号').fill(docNo);
  await page.getByLabel('证件有效期').fill('2035-12-31');
  await next(page);
  await expect(page.getByTestId('step-agree')).toBeVisible();
  await page.getByLabel('我已阅读并同意《客户协议》（v1）').check();
  await page.getByLabel('我已阅读并了解《风险揭示》（v1）').check();
  await next(page);
  await expect(page.getByTestId('step-files')).toBeVisible();
  await page.getByTestId('file-ID_FRONT').setInputFiles({ name: 'front.png', mimeType: 'image/png', buffer: png(320, 200, [70, 130, 180]) });
  await page.getByTestId('file-ID_BACK').setInputFiles({ name: 'back.png', mimeType: 'image/png', buffer: png(320, 200, [90, 160, 120]) });
  await page.getByTestId('file-SELFIE').setInputFiles({ name: 'selfie.png', mimeType: 'image/png', buffer: png(240, 240, [200, 150, 90]) });
  await page.getByTestId('file-ADDRESS_PROOF').setInputFiles({ name: 'address.pdf', mimeType: 'application/pdf', buffer: pdf('Proof of address (test)') });
  await next(page);
  await expect(page.getByTestId('step-confirm')).toContainText(`****${docNo.slice(-4)}`);
  await page.getByTestId('kyc-submit').click();
  await expect(page.getByTestId('kyc-pending')).toContainText('审核中');
  const app1 = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond} AND a.version_no = 1;`);
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${app1};`)).toBe('SUBMITTED');
  expect(sql(`SELECT GROUP_CONCAT(CONCAT(g.agreement, ':', g.version) ORDER BY g.agreement) FROM customer_agreement g JOIN customer c ON c.id = g.customer_id WHERE ${cond};`)).toBe('RISK:v1,TERMS:v1');
  expect(sql(`SELECT GROUP_CONCAT(kind ORDER BY kind) FROM kyc_doc_use WHERE application_id = ${app1};`)).toBe('ADDRESS_PROOF,ID_BACK,ID_FRONT,SELFIE');
  const approval1 = sql(`SELECT approval_no FROM approval WHERE type = 'KYC' AND ref_id = '${app1}';`);

  // ④ 后台 K1（1280 宽）：领取、点开自拍（记审计）、按项驳回自拍"看不清"
  const adminCtx = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  const admin = await adminCtx.newPage();
  await adminLogin(admin, k1);
  await openAndClaim(admin, approval1);
  const block = admin.getByTestId('kyc-block');
  await expect(block).toContainText('Rina Verify');
  await expect(block.getByTestId('kyc-last4')).toHaveText(`****${docNo.slice(-4)}`);
  await block.getByTestId('doc-SELFIE').click();
  await expect(admin.getByTestId('doc-viewer').getByTestId('doc-img')).toBeVisible();
  await (await shownDialog(admin)).getByRole('button', { name: 'Close' }).click();
  await expect(admin.getByTestId('doc-viewer')).toHaveCount(0);
  await admin.getByRole('button', { name: /^驳\s?回$/ }).click();
  await admin.getByTestId('reject-items').getByRole('checkbox', { name: '自拍' }).check();
  await admin.getByRole('combobox', { name: '自拍的原因' }).click();
  await dropdownOption(await shownSelectDropdown(admin), '看不清').click();
  await admin.getByRole('button', { name: '确认驳回' }).click();
  await expect(admin.getByTestId('done')).toHaveText('已驳回');

  // ⑤ 门户：首页"去补件" → 认证页只写自拍被驳回、其余"已通过不用重传"，只有自拍一个上传位；补传后回到审核中
  await page.goto('/');
  await expect(page.getByTestId('kyc-state')).toContainText('认证没通过，请按原因补传');
  await page.getByRole('button', { name: '去补件' }).click();
  await expect(page.getByTestId('kyc-reasons')).toHaveText('自拍：看不清');
  await expect(page.getByTestId('kyc-accepted')).toContainText('证件正面、证件反面、地址证明、个人资料');
  await expect(page.getByTestId('step-files')).toBeVisible();
  await expect(page.locator('[data-testid^="file-"]')).toHaveCount(1);
  await page.getByTestId('file-SELFIE').setInputFiles({ name: 'selfie2.png', mimeType: 'image/png', buffer: png(240, 240, [180, 120, 200]) });
  await next(page);
  await page.getByTestId('kyc-submit').click();
  await expect(page.getByTestId('kyc-pending')).toContainText('审核中');
  const app2 = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond} AND a.version_no = 2;`);
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${app1};`)).toBe('REJECTED');
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${app2};`)).toBe('SUBMITTED');
  // 沿用：除自拍外三个文件和 v1 是同一行 kyc_doc（kyc_doc_use），自拍是新的
  expect(
    sql(`SELECT GROUP_CONCAT(CONCAT(u2.kind, ':', u1.doc_id = u2.doc_id) ORDER BY u2.kind) FROM kyc_doc_use u2 JOIN kyc_doc_use u1 ON u1.kind = u2.kind AND u1.application_id = ${app1} WHERE u2.application_id = ${app2};`),
  ).toBe('ADDRESS_PROOF:1,ID_BACK:1,ID_FRONT:1,SELFIE:0');
  const approval2 = sql(`SELECT approval_no FROM approval WHERE type = 'KYC' AND ref_id = '${app2}';`);

  // ⑥ 后台：新单"第 2 次提交，已驳回 1 次"→ 领取 → 通过
  await openAndClaim(admin, approval2);
  await expect(admin.getByTestId('kyc-block')).toContainText('第 2 次提交，已驳回 1 次');
  await admin.getByRole('button', { name: /^通\s?过$/ }).click();
  await (await shownDialog(admin)).getByRole('button', { name: /^通\s?过$/ }).click();
  await expect(admin.getByTestId('done')).toHaveText('已通过');
  await adminCtx.close();

  // ⑦ 门户：认证页"已认证"、首页不再提示去认证、"我的"认证状态已认证；库里 APPROVED、居住国家回写；客户收到通过邮件
  await page.goto('/kyc');
  await expect(page.getByTestId('kyc-approved')).toContainText('已认证');
  await page.getByRole('link', { name: '首页' }).click();
  await expect(page.getByTestId('kyc-state')).toHaveText('已认证');
  await expect(page.getByTestId('go-kyc')).toHaveCount(0);
  await page.getByRole('link', { name: '我的' }).click();
  await expect(page.getByTestId('me-kyc')).toHaveText('已认证');
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${app2};`)).toBe('APPROVED');
  expect(sql(`SELECT c.country_code FROM customer c WHERE ${cond};`)).toBe('TH');
  await expect.poll(async () => (await mailsTo(email)).filter((m) => m.text.includes('认证已通过') || m.text.includes('Verification approved')).length, { timeout: 30_000 }).toBe(1);
});
