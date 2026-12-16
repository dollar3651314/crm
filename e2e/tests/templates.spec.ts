import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, ops, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// 设置 › 通知模板（第 1 批 D3b）：真的经 Nginx → crm-app → MySQL → 假邮箱。
// 超管从菜单"设置"进通知模板 → 编辑"2FA 被重置" → 写网址就近报错、预览挡住 → 改好后预览显示新主题 → 原因 + 二次确认保存 →
// 列表提示"已保存为第 N 版" → 安全提醒邮箱收到"通知模板被改" → 服务器命令重置一个员工的 2FA，他收到的信用的是新主题 →
// 审计日志里有一条高风险的"改通知模板"。最后把文字改回原样（又存一版，模板只增不改）。
// 财务（没有 XT-06）点"设置"是占位页、没有"通知模板"标签，直接打开模板地址看到"没有权限"。
test.setTimeout(150_000);

const ALERT_TO = 'security-alert@crm.example.test';
const KEY = 'E49_RESET';

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

async function saveZhSubject(page: Page, subject: string, reason: string) {
  await page.goto(`/admin/settings/templates/${KEY}`);
  await page.getByTestId('tab-zh').click();
  const s = page.getByRole('textbox', { name: '邮件主题', exact: true });
  await s.fill(subject);
  await expect(page.getByTestId('preview-subject')).toContainText(subject);
  await page.getByLabel('原因（必填，写进审计）').fill(reason);
  await page.getByRole('checkbox').check();
  await page.getByTestId('save').click();
  await expect(page).toHaveURL(/\/admin\/settings\/templates$/);
  await expect(page.getByTestId('done')).toBeVisible();
}

test('TZ-3 TZ-4：超管改"2FA 被重置"的主题 → 网址就近报错 → 保存 → 安全提醒邮件 + 下一封信用新文字 + 审计；财务没有权限', async ({ page, browser }) => {
  resetRateLimits();
  const sa = seedStaff('E2E 模板超管', 'sa');
  const victim = seedStaff('E2E 模板收信人', 'cs');
  const fn = seedStaff('E2E 模板财务', 'fn');
  const original = sql(`SELECT subject FROM notify_template WHERE template_key = '${KEY}' AND lang = 'zh' ORDER BY version DESC LIMIT 1;`);
  const v0 = Number(sql(`SELECT MAX(version) FROM notify_template WHERE template_key = '${KEY}';`));
  const before = (await mailsTo(ALERT_TO)).length;
  const marker = `e2e-${Date.now() % 100000}`;
  const newSubject = `你的 2FA 已被重置（${marker}）`;

  await login(page, sa);
  // ① 菜单"设置" → 第 1 批 D4-c 起超管（有 XT-04）先进"提醒邮箱"（原型设置页的第一个标签）→ 点"通知模板"标签进模板列表
  await page.getByRole('link', { name: '设置' }).first().click();
  await expect(page).toHaveURL(/\/admin\/settings\/alert-recipients$/);
  await page.getByRole('tab', { name: '通知模板' }).click();
  await expect(page).toHaveURL(/\/admin\/settings\/templates$/);
  await expect(page.getByTestId(`ver-${KEY}`)).toContainText(`第 ${v0} 版`);
  await page.getByTestId(`edit-${KEY}`).click();
  await expect(page).toHaveURL(new RegExp(`/admin/settings/templates/${KEY}$`));

  // ② 正文里写网址：就近报错、中文标签页有红点、预览挡住；保存被拒（前端不送，后端也会 400）
  const body = page.getByRole('textbox', { name: '正文', exact: true });
  const zhBody = await body.inputValue();
  await body.fill(`${zhBody} 详见 www.example.com`);
  await expect(page.getByTestId('err-zh.body')).toContainText('不能写网址');
  await expect(page.getByTestId('preview-blocked')).toBeVisible();
  await body.fill(zhBody);
  await expect(page.getByTestId('err-zh.body')).toHaveCount(0);

  // 有没保存的修改时点"取消"先问：留下继续改 → 文字还在（PR #19 产品审查 🟡7）
  await body.fill(`${zhBody}！`);
  await page.getByRole('link', { name: '取消' }).click();
  await page.getByRole('button', { name: '留下继续改' }).click();
  await expect(page).toHaveURL(new RegExp(`/admin/settings/templates/${KEY}$`));
  await expect(body).toHaveValue(`${zhBody}！`);
  await body.fill(zhBody);

  // ③ 改主题 → 预览显示新主题（中英合在一封里） → 原因 + 二次确认 → 保存
  await saveZhSubject(page, newSubject, `e2e 改模板 ${marker}`);
  await expect(page.getByTestId('done')).toContainText(`第 ${v0 + 1} 版`);
  await expect(page.getByTestId(`ver-${KEY}`)).toContainText(`第 ${v0 + 1} 版`);
  expect(sql(`SELECT GROUP_CONCAT(lang ORDER BY id) FROM notify_template WHERE template_key = '${KEY}' AND version = ${v0 + 1};`)).toBe('zh,en');

  try {
    // ④ 安全提醒邮箱收到固定正文的提醒，带改前改后
    await expect
      .poll(async () => (await mailsTo(ALERT_TO)).slice(before).filter((m) => m.subject.includes('通知模板被改') && m.text.includes(marker)).length, { timeout: 20_000 })
      .toBe(1);

    // ⑤ 下一封真信用的是新主题：服务器命令重置 victim 的 2FA
    const r = ops('/internal/ops/reset-2fa', {
      staff: victim.email,
      operator: 'Amos',
      reason: 'e2e 模板验收',
      identity: { path: 'ssh-key', loginUser: 'amos', loginUid: '1000', sudoUser: 'amos', tty: 'pts/0', sshKeyFingerprint: 'SHA256:e2e' },
    });
    expect(r.status).toBe(200);
    await expect.poll(async () => (await mailsTo(victim.email)).map((m) => m.subject), { timeout: 20_000 }).toContain(`${newSubject} / Your 2FA has been reset`);

    // ⑥ 审计日志：一条高风险的"改通知模板"，原因是刚写的
    expect(sql(`SELECT action, high_risk, reason FROM audit_log WHERE object_type = 'template' AND object_id = '${KEY}' ORDER BY id DESC LIMIT 1;`)).toBe(`改通知模板\t1\te2e 改模板 ${marker}`);
    await page.goto('/admin/audit');
    const q = page.getByRole('searchbox', { name: /搜经办人/ });
    await q.fill(marker);
    await q.press('Enter');
    await expect(page.locator('.au-table tbody tr.ant-table-row').filter({ hasText: '改通知模板' }).first()).toBeVisible();
    // 编辑页"查看修改记录"：跳审计日志、只看这个模板，对象显示模板的中文名（PR #19 产品审查 🟡3 🟡4）
    await page.goto(`/admin/settings/templates/${KEY}`);
    await page.getByTestId('history').click();
    await expect(page).toHaveURL(/\/admin\/audit$/);
    await expect(page.getByRole('searchbox', { name: '对象编号' })).toHaveValue(KEY);
    const mine = page.locator('.au-table tbody tr.ant-table-row').filter({ hasText: marker });
    await expect(mine.first()).toContainText('2FA 已被重置（给本人）');
    await expect(page.locator('.au-table tbody tr.ant-table-row').filter({ hasNotText: '改通知模板' })).toHaveCount(0);

    // ⑦ 财务（有 XT-08 审计日志、没有 XT-06）：菜单里有"设置"（设置页的权限点含 XT-08），点进去是占位页、没有"通知模板"标签；直接打开模板地址看到没有权限。
    // 先等菜单画出来（"审计日志"）再判断，不然"数量为 0"在菜单还没画时就会误过（本机第一次就是这样误过、CI 才抓到）
    const c2 = await browser.newContext();
    const p2 = await c2.newPage();
    await login(p2, fn);
    await expect(p2.getByRole('link', { name: '审计日志' }).first()).toBeVisible();
    await p2.getByRole('link', { name: '设置' }).first().click();
    await expect(p2).toHaveURL(/\/admin\/settings$/);
    await expect(p2.getByRole('tab', { name: '通知模板' })).toHaveCount(0);
    await p2.goto('/admin/settings/templates');
    await expect(p2.getByText('没有权限', { exact: true }).first()).toBeVisible();
    await c2.close();
  } finally {
    // 改回原样（又存一版）
    await saveZhSubject(page, original, `e2e 改回原样 ${marker}`);
  }
});
