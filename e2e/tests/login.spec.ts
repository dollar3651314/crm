import { expect, test } from '../support/fixtures';
import { E2E_PASSWORD, base32, mailsTo, nextStep, ops, resetRateLimits, seedStaff, sql, totp } from '../support/backend';

// 后台登录整条路（第 1 批 B）：真的经 Nginx → crm-app → MySQL / Redis，邮件真的发到 mt5-sim 的假邮箱。
// 不带测试管理员请求头（这里测的就是登录本身）。
test.setTimeout(120_000);
// 每个用例先清按 IP 的登录限次（别的登录用例都这么做）：这一个文件跑一遍就要 11 次（每整分钟上限 20），
// 一分钟内连着跑两遍（--repeat-each、本机重跑）第二遍就被 429"操作太频繁"挡住，结果取决于前面跑了什么、跨没跨整分钟（2026-12-11 实测）。
test.beforeEach(() => resetRateLimits());

test('AC-14-56 AC-14-63 AC-14-65 打开深链接先去登录页，邮箱 + 密码 + 2FA 后回到原页；服务器命令重置 2FA 后会话失效，重新登录只能先验邮箱验证码、绑新 2FA，绑好再登录回原页', async ({ page }) => {
  const f9 = seedStaff('E2E 财务');
  // ① 没登录打开深链接 → 登录页，登录后回到原页
  await page.goto('/admin/customers?tab=kyc');
  await expect(page).toHaveURL(/\/admin\/login\?back=%2Fcustomers%3Ftab%3Dkyc/);
  await page.getByLabel('邮箱').fill(f9.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await expect(page.getByText('已验证密码。请输入 Authenticator 上的 2FA 6 位码。', { exact: true })).toBeVisible();
  await page.getByLabel('6 位码').fill(totp(f9.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/customers\?tab=kyc$/);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('客户');
  await expect(page.getByTestId('me-name')).toHaveText('E2E 财务');

  // ② 服务器命令 crm reset-2fa 进容器的那一半：不写经办人、不写原因都拒绝；写全后重置
  expect(ops('/internal/ops/reset-2fa', { staff: f9.email, reason: '手机丢了', identity: { path: 'ssh-key', loginUser: 'amos' } }).status).toBe(400);
  expect(ops('/internal/ops/reset-2fa', { staff: f9.email, operator: 'Amos', identity: { path: 'ssh-key', loginUser: 'amos' } }).status).toBe(400);
  const r = ops('/internal/ops/reset-2fa', {
    staff: f9.email,
    operator: 'Amos',
    reason: '手机丢了',
    identity: { path: 'ssh-key', loginUser: 'amos', loginUid: '1000', sudoUser: 'amos', tty: 'pts/0', sshKeyFingerprint: 'SHA256:e2e' },
  });
  expect(r.status).toBe(200);
  expect(sql(`SELECT actor_name, reason, high_risk FROM audit_log WHERE object_type = 'staff' AND object_id = '${f9.id}' AND action = '重置 2FA';`)).toBe('服务器命令·Amos\t手机丢了\t1');

  // ③ 会话已失效：点下一页就回登录页；密码对了只能进"绑定 2FA"
  await page.getByRole('link', { name: '资金管理' }).click();
  await expect(page).toHaveURL(/\/admin\/login\?back=%2Ffunds&reason=SESSION_REVOKED$/);
  await page.getByLabel('邮箱').fill(f9.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await expect(page.getByText('你的 2FA 已被超管重置。先验邮箱验证码，再绑定新的 2FA（24 小时内要绑好）。', { exact: true })).toBeVisible();
  await expect(page.getByLabel('6 位码')).toHaveCount(0);
  await expect(page.getByRole('button', { name: '绑定' })).toBeDisabled();
  // 重置通知真的发到了 F9 的邮箱（假邮箱）
  await expect.poll(async () => (await mailsTo(f9.email)).map((m) => m.subject), { timeout: 20_000 }).toContain('你的 2FA 已被重置 / Your 2FA has been reset');

  // ④ 发邮箱验证码，从假邮箱里取出来，验过才出新的二维码
  await page.getByRole('button', { name: '发送验证码' }).click();
  let code = '';
  await expect
    .poll(
      async () => {
        const m = (await mailsTo(f9.email)).find((x) => /\b\d{6}\b/.test(x.text) && !x.subject.includes('重置'));
        code = m ? (m.text.match(/\b(\d{6})\b/) as RegExpMatchArray)[1] : '';
        return code;
      },
      { timeout: 20_000 },
    )
    .toMatch(/^\d{6}$/);
  await page.getByLabel('邮箱验证码').fill(code);
  await page.getByRole('button', { name: '验证' }).click();
  await expect(page.getByRole('img', { name: /二维码/ })).toBeVisible();
  const secret = base32(await page.getByTestId('manual-key').innerText());
  expect(secret.length).toBe(20);
  await page.getByLabel('Authenticator 上的 6 位码').fill(totp(secret));
  await page.getByRole('button', { name: '绑定' }).click();
  await expect(page.getByText('新的 2FA 已绑好，请输入它上面的 6 位码登录', { exact: true })).toBeVisible();

  // ⑤ 同一个 30 秒档的码用过了，等到下一档再登录，回到原页
  await nextStep();
  await page.getByLabel('6 位码').fill(totp(secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/funds$/);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('资金管理');
});

test('AC-14-59 连错 5 次密码锁定：对的密码也进不去，页面提示剩余分钟数', async ({ page }) => {
  const f8 = seedStaff('E2E 锁定');
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(f8.email);
  for (let i = 0; i < 5; i++) {
    await page.getByLabel('密码').fill('wrong-password');
    await page.getByRole('button', { name: '下一步' }).click();
    await expect(page.getByTestId('login-error')).toBeVisible();
  }
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await expect(page.getByTestId('login-error')).toHaveText(/失败次数过多，账号已锁定，请 1[45] 分钟后再试/);
  expect(sql(`SELECT result, COUNT(*) FROM login_log WHERE staff_id = ${f8.id} GROUP BY result ORDER BY result;`)).toBe('BAD_PASSWORD\t5\nLOCKED\t1');
});

test('客户端 IP：经 Nginx 进来时伪造的 X-Forwarded-For 不认（默认谁的都不认），登录日志记的是直接连上来的那一端（PR #8 运维安全 🔴1）', async ({ request }) => {
  const email = `e2e-xff-${Date.now()}@example.test`;
  const res = await request.post('/api/admin/auth/login', { data: { email, password: 'wrong-password' }, headers: { 'X-Forwarded-For': '203.0.113.77' } });
  expect(res.status()).toBe(401);
  const ip = sql(`SELECT ip FROM login_log WHERE email_lc = '${email}';`);
  expect(ip).toMatch(/^[0-9a-f.:]+$/);
  expect(ip).not.toBe('203.0.113.77');
});
