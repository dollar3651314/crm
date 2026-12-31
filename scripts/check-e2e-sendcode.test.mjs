// scripts/check-e2e-sendcode.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { fileProblems, checkRepo } from './check-e2e-sendcode.mjs';

const n = (body) => fileProblems(`test('x', async ({ page }) => {\n${body}\n});\n`).length;
const CLICK = "  await page.getByRole('button', { name: '发送验证码' }).click();\n";
const CODE = '  await page.getByLabel(\'验证码\').fill(await codeFor(email));\n';
const SENT = "  await expect(page.getByTestId('code-sent')).toContainText(`验证码正在发往 ${email}`);\n";

test('正例：点完先断言 code-sent / "正在发往"再取码；用 sendRegisterCode；只调 codeFor 不点发送（接口注册）不管', () => {
  assert.equal(n(CLICK + SENT + CODE), 0);
  assert.equal(n(CLICK + "  await expect(page.getByText('验证码已发送到 a@b.c')).toBeVisible();\n" + CODE), 0);
  assert.equal(n('  await sendRegisterCode(page, email);\n' + CODE), 0);
  assert.equal(n("  const reg = await req.post('/x', { data: { code: await codeFor(email) } });\n"), 0);
});

test('仓库现状通过（门户注册 5 处都经 sendRegisterCode）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('#295 合并时的原样：选国家 → fill 邮箱 → 点发送 → 直接 codeFor，报出来', () => {
  assert.equal(n("  await page.getByLabel('邮箱').fill(email);\n" + CLICK + CODE), 1);
});

test('绕过：中间只断言了别的、断言带 .not、locator 先存变量再点、name 写成正则、getByText 点、codeFor 嵌在别的调用里，都报', () => {
  assert.equal(n(CLICK + "  await expect(page.getByLabel('邮箱')).toHaveValue(email);\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).not.toBeVisible();\n" + CODE), 1);
  assert.equal(n("  const send = page.getByRole('button', { name: '发送验证码' });\n  await send.click();\n" + CODE), 1);
  assert.equal(n("  await page.getByRole('button', { name: /^发送验证码$/ }).click();\n" + CODE), 1);
  assert.equal(n("  await page.getByText('发送验证码').click();\n" + CODE), 1);
  assert.equal(n(CLICK + '  const c = String(await codeFor(email));\n'), 1);
  assert.equal(n(CLICK + "  page.getByTestId('code-sent');\n" + CODE), 1);
});
