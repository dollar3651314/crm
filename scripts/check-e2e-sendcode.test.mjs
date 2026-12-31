// scripts/check-e2e-sendcode.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { fileProblems, checkRepo, SENDS } from './check-e2e-sendcode.mjs';

const n = (body) => fileProblems(`test('x', async ({ page }) => {\n${body}\n});\n`).length;
const nf = (src) => fileProblems(src).length;
const CLICK = "  await page.getByRole('button', { name: '发送验证码' }).click();\n";
const CODE = "  await page.getByLabel('验证码').fill(await codeFor(email));\n";
const SENT = "  await expect(page.getByTestId('code-sent')).toContainText(`验证码正在发往 ${email}`);\n";
const API = "  const reg = await req.post('/x', { data: { code: await codeFor(email) } });\n";

test('正例：点完先断言 code-sent 带"正在发往"再取码；toHaveText、expect.soft、{ timeout }、expect 带说明；sendRegisterCode；只调 codeFor 不点发送不管', () => {
  assert.equal(n(CLICK + SENT + CODE), 0);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toHaveText('验证码正在发往 a@b.c');\n" + CODE), 0);
  assert.equal(n(CLICK + "  await expect.soft(page.getByTestId('code-sent')).toContainText('正在发往', { timeout: 5000 });\n" + CODE), 0);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent'), '提示（expect 第二个参数是说明）').toContainText('验证码正在发往');\n" + CODE), 0);
  assert.equal(n('  await sendRegisterCode(page, email);\n' + CODE), 0);
  assert.equal(n(API), 0);
});

test('正例：发码 testid 配自己的提示——出金 wd-send-code → wd-notice（顶层 const 文字）、改密码 pwd-send → pwd-sent；codeAfter 也算取码', () => {
  assert.deepEqual(Object.keys(SENDS).sort(), ['pwd-send', 'wd-send-code']);
  assert.equal(nf("const CODE_SENT = '验证码已发出，请查收邮箱。';\ntest('x', async ({ page }) => {\n  await page.getByTestId('wd-send-code').click();\n  await expect(page.getByTestId('wd-notice')).toHaveText(CODE_SENT);\n  await page.getByTestId('wd-code').fill(await codeFor(email, 0));\n});\n"), 0);
  assert.equal(n("  await dlg.getByTestId('pwd-send').click();\n  await expect(dlg.getByTestId('pwd-sent')).toContainText('验证码已发出');\n  await dlg.getByLabel('验证码').fill(await codeAfter(email, seen));\n"), 0);
});

test('不误报（#307 审查 🟡1）：前一个 test 做完、后一个 test 走接口取码；顶层辅助函数里点 + 断言、外面取码；包在 describe 里', () => {
  assert.equal(nf(`test('a', async ({ page }) => {\n${CLICK}${SENT}${CODE}});\ntest('b', async ({ request: req }) => {\n${API}});\n`), 0);
  assert.equal(nf(`async function send(page, email) {\n${CLICK}${SENT}}\ntest('a', async ({ page }) => {\n  await send(page, email);\n${CODE}});\n`), 0);
  assert.equal(nf(`test.describe('d', () => {\n  test('a', async ({ page }) => {\n${CLICK}${SENT}${CODE}  });\n  test('b', async ({ request: req }) => {\n${API}  });\n});\n`), 0);
  // 前一个 test 只点发送、看限次提示（不取码），后一个 test 走接口取码：各算各的
  assert.equal(nf(`test('a', async ({ page }) => {\n${CLICK}  await expect(page.getByText('请 60 秒后再试')).toBeVisible();\n});\ntest('b', async ({ request: req }) => {\n${API}});\n`), 0);
});

test('仓库现状通过（门户注册 5 处经 sendRegisterCode，出金、改密码各 1 处断言了提示文字）', () => {
  assert.deepEqual(checkRepo(), []);
});

test('#295 合并时的原样：选国家 → fill 邮箱 → 点发送 → 直接 codeFor，报出来', () => {
  assert.equal(n("  await page.getByLabel('邮箱').fill(email);\n" + CLICK + CODE), 1);
});

test('绕过（#307 审查 🟡2）：toBeHidden、toHaveCount(0)、toBeVisible、{ visible: false }、存进变量再 .not、文字只有"已发送"、带 .not、expect 和匹配器之间夹东西，都不算', () => {
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toBeHidden();\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toHaveCount(0);\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toBeVisible();\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toContainText('验证码正在发往', { visible: false });\n" + CODE), 1);
  assert.equal(n(CLICK + "  const e = expect(page.getByTestId('code-sent'));\n  await e.not.toBeVisible();\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toContainText('已发送');\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByText('验证码已发送到 a@b.c')).toBeVisible();\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).not.toContainText('正在发往');\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect.soft(page.getByTestId('code-sent')).not.toHaveText('正在发往');\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).resolves.toContainText('正在发往');\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toContainText(someVar);\n" + CODE), 1);
  assert.equal(n(CLICK + "  await expect(page.getByTestId('code-sent')).toHaveValue('验证码正在发往 a@b.c');\n" + CODE), 1);
  assert.equal(n(CLICK + "  await check(page.getByTestId('code-sent')).toContainText('验证码正在发往');\n" + CODE), 1);
});

test('绕过（#307 审查 🟡3）：发码 testid 点完直接取码；testid 对不上（点 pwd-send 断言 code-sent）；wd-notice 断言的不是"已发出"', () => {
  assert.equal(n("  await page.getByTestId('wd-send-code').click();\n  await page.getByTestId('wd-code').fill(await codeFor(email, 0));\n"), 1);
  assert.equal(n("  await dlg.getByTestId('pwd-send').click();\n  await dlg.getByLabel('验证码').fill(await codeAfter(email, seen));\n"), 1);
  assert.equal(n("  await dlg.getByTestId('pwd-send').click();\n" + SENT + "  await dlg.getByLabel('验证码').fill(await codeAfter(email, seen));\n"), 1);
  assert.equal(n("  await page.getByTestId('wd-send-code').click();\n  await expect(page.getByTestId('wd-notice')).toHaveText('请先填地址');\n  await page.getByTestId('wd-code').fill(await codeFor(email, 0));\n"), 1);
});

test('绕过：中间只断言了别的、locator 存变量再点、.first() 再点、name 写成正则、getByText 点、tap、codeFor 嵌在别的调用里、test.step 里点外面取码，都报', () => {
  assert.equal(n(CLICK + "  await expect(page.getByLabel('邮箱')).toHaveValue(email);\n" + CODE), 1);
  assert.equal(n("  const send = page.getByRole('button', { name: '发送验证码' });\n  await send.click();\n" + CODE), 1);
  assert.equal(n("  const send = page.getByTestId('wd-send-code');\n  await send.click();\n" + CODE), 1);
  assert.equal(n("  await page.getByRole('button', { name: '发送验证码' }).first().click();\n" + CODE), 1);
  assert.equal(n("  await page.getByRole('button', { name: /^发送验证码$/ }).click();\n" + CODE), 1);
  assert.equal(n("  await page.getByText('发送验证码').click();\n" + CODE), 1);
  assert.equal(n("  await page.getByTestId('pwd-send').tap();\n" + CODE), 1);
  assert.equal(n(CLICK + '  const c = String(await codeFor(email));\n'), 1);
  assert.equal(n(CLICK + "  page.getByTestId('code-sent');\n" + CODE), 1);
  assert.equal(n("  await test.step('发码', async () => {\n  " + CLICK + "  });\n" + CODE), 1);
});

test('绕过（#307 审查 🟡1 修法本身）：辅助函数了结的是它自己的点击；同一个 test 里前面了结了、后面又点一次没断言，还是报', () => {
  assert.equal(nf(`async function send(page, email) {\n${CLICK}${SENT}}\ntest('a', async ({ page }) => {\n  await send(page, email);\n${CLICK}${CODE}});\n`), 1);
  assert.equal(n(CLICK + SENT + CODE + CLICK + CODE), 1);
  assert.equal(nf(`test.describe('d', () => {\n  test('a', async ({ page }) => {\n${CLICK}${CODE}  });\n});\n`), 1);
});
