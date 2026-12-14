import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { deflateSync } from 'node:zlib';
import { randomBytes } from 'node:crypto';

// 第 2 批 F3 主路径（Amos 2026-12-14"只做主流程"）：后台 KYC 审核走真界面——批量领取（逐张跳过原因）→ 看资料、点开自拍大图（水印、记审计）、
// 点开 PDF 地址证明（pdf.js 只画 canvas，/admin 的 CSP 下 worker 能跑）→ 按项驳回自拍 →（客户用门户接口补自拍）→ 领取、通过。
// KYC 单用门户接口直接造（方案第 7 节）。证件文件不留 trace。测试数据只用 example.test 邮箱。
test.use({ trace: 'off' });
test.setTimeout(150_000);

const PASSWORD = 'Portal-f3-pass-9';
const CSP = "script-src 'self'; worker-src 'self' blob:; object-src 'none'; frame-ancestors 'none'";

/** 一张纯色 PNG（真能显示，截图里看得出是图） */
function png(w: number, h: number, rgb: [number, number, number]): Buffer {
  const crcTable = Array.from({ length: 256 }, (_, n) => {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    return c >>> 0;
  });
  const crc = (b: Buffer) => {
    let c = 0xffffffff;
    for (const x of b) c = crcTable[(c ^ x) & 0xff] ^ (c >>> 8);
    return (c ^ 0xffffffff) >>> 0;
  };
  const chunk = (type: string, data: Buffer) => {
    const len = Buffer.alloc(4);
    len.writeUInt32BE(data.length);
    const td = Buffer.concat([Buffer.from(type, 'ascii'), data]);
    const c = Buffer.alloc(4);
    c.writeUInt32BE(crc(td));
    return Buffer.concat([len, td, c]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8;
  ihdr[9] = 2;
  const row = Buffer.concat([Buffer.from([0]), Buffer.from(Array.from({ length: w }, () => rgb).flat())]);
  const raw = Buffer.concat(Array.from({ length: h }, () => row));
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), chunk('IHDR', ihdr), chunk('IDAT', deflateSync(raw)), chunk('IEND', Buffer.alloc(0))]);
}

/** 一页的最小 PDF（画一个方框和一行字），xref 偏移按实际算 */
function pdf(text: string): Buffer {
  const content = `0.2 0.4 0.8 rg 40 40 520 300 re f BT /F1 28 Tf 1 1 1 rg 60 300 Td (${text}) Tj ET`;
  const objs = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 380] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>',
    `<< /Length ${content.length} >>\nstream\n${content}\nendstream`,
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
  ];
  let out = '%PDF-1.4\n';
  const offs: number[] = [];
  objs.forEach((o, i) => {
    offs.push(out.length);
    out += `${i + 1} 0 obj\n${o}\nendobj\n`;
  });
  const xref = out.length;
  out += `xref\n0 ${objs.length + 1}\n0000000000 65535 f \n${offs.map((o) => `${String(o).padStart(10, '0')} 00000 n \n`).join('')}`;
  out += `trailer\n<< /Size ${objs.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return Buffer.from(out, 'latin1');
}

const q = (s: string) => `'${s.replace(/'/g, "\\'")}'`;

/** 注册一个客户、提交一份 KYC（身份证正反面、自拍为 PNG，地址证明为 PDF）；返回门户会话、邮箱、审批单号 */
async function customerWithKyc(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], tag: string) {
  const portal = await playwright.request.newContext();
  const email = `f3-${tag}-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await portal.post('/api/portal/auth/register', { data: { email, code, password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  const sub = await portal.post('/api/portal/kyc', {
    multipart: {
      docType: 'ID_CARD',
      docNo: `F3${randomBytes(5).toString('hex').toUpperCase()}`,
      expiry: '2035-12-31',
      birthDate: '1990-01-01',
      country: 'TH',
      nationality: 'TH',
      fullName: `审核测试${tag}`,
      address: '1 Test Road, Bangkok',
      phone: '+66812345678',
      terms: 'v1',
      risk: 'v1',
      front: { name: 'front.png', mimeType: 'image/png', buffer: png(320, 200, [70, 130, 180]) },
      back: { name: 'back.png', mimeType: 'image/png', buffer: png(320, 200, [90, 160, 120]) },
      selfie: { name: 'selfie.png', mimeType: 'image/png', buffer: png(240, 240, [200, 150, 90]) },
      addressProof: { name: 'addr.pdf', mimeType: 'application/pdf', buffer: pdf('Proof of address (test)') },
    },
    timeout: 60_000,
  });
  expect(sub.status(), await sub.text()).toBe(200);
  const cond = `c.email_lc = ${q(email)}`;
  const app = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond} ORDER BY a.id DESC LIMIT 1;`);
  const approvalId = sql(`SELECT id FROM approval WHERE type = 'KYC' AND ref_id = '${app}';`);
  const approvalNo = sql(`SELECT approval_no FROM approval WHERE id = ${approvalId};`);
  return { portal, email, cond, app, approvalId, approvalNo };
}

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test.beforeEach(() => resetRateLimits());

test('AC-16-52 AC-36-01 后台 KYC 审核主路径（真界面）：批量领取逐张写跳过原因 → 看资料（后 4 位）、点开自拍大图记审计、PDF 画成 canvas → 按项驳回自拍 → 客户补自拍 → 领取、通过', async ({ page, playwright }) => {
  const a = await customerWithKyc(playwright, 'a');
  const b = await customerWithKyc(playwright, 'b');
  const k1 = seedStaff('E2E 审核K1', 'cs');
  const k2 = seedStaff('E2E 审核K2', 'cs');

  // ① K1 登录，审批中心"我的待办"里勾 a、b 两张；勾完之后 K2 用接口抢先领走 b（真实并发），
  //    K1 再点批量领取：领到 1 张、跳过 1 张（逐张写原因）
  await login(page, k1);
  const csp = await page.request.get('/admin/approvals');
  expect(csp.headers()['content-security-policy']).toBe(CSP);
  await page.goto('/admin/approvals?tab=mine');
  for (const no of [a.approvalNo, b.approvalNo]) {
    await page.getByRole('checkbox', { name: no, exact: true }).check();
  }
  const k2ctx = await playwright.request.newContext();
  const step = await k2ctx.post('/api/admin/auth/login', { data: { email: k2.email, password: E2E_PASSWORD } });
  expect((await k2ctx.post('/api/admin/auth/totp', { data: { ticket: (await step.json()).ticket, code: totp(k2.secret) } })).status()).toBe(200);
  expect((await k2ctx.post(`/api/admin/approvals/${b.approvalId}/claim`)).status()).toBe(200);
  await k2ctx.dispose();
  await page.getByRole('button', { name: /批量领取/ }).first().click();
  const done = page.getByTestId('done');
  await expect(done).toContainText('领到 1 张，跳过 1 张');
  await expect(done.getByTestId('batch-skips')).toHaveText(`${b.approvalNo} 跳过：别人已领取`);

  // ② 打开 a：KYC 审核块，证件号只显示后 4 位；打开详情不取证件
  const docRequests: string[] = [];
  page.on('request', (r) => r.url().includes('/doc/') && docRequests.push(r.url()));
  await page.getByRole('link', { name: a.approvalNo, exact: true }).click();
  const block = page.getByTestId('kyc-block');
  await expect(block).toContainText(`审核测试a`);
  await expect(block.getByTestId('kyc-last4')).toHaveText(/^\*{4}[0-9A-F]{4}$/);
  expect(docRequests).toEqual([]);

  // ③ 点开自拍：大图有水印、没有下载链接；审计多一条"查看证件"
  const audits = () => Number(sql(`SELECT COUNT(*) FROM audit_log WHERE object_type = 'kyc_doc' AND action = '查看证件' AND actor_id = ${k1.id};`));
  const before = audits();
  await block.getByTestId('doc-SELFIE').click();
  const viewer = page.getByTestId('doc-viewer');
  await expect(viewer.getByTestId('doc-img')).toBeVisible();
  await expect(viewer.getByTestId('watermark')).toContainText('内部资料 · E2E 审核K1');
  await expect(viewer.getByRole('link')).toHaveCount(0);
  expect(audits()).toBe(before + 1);
  await page.getByRole('dialog').getByRole('button', { name: 'Close' }).click();
  await expect(viewer).toHaveCount(0);

  // ④ 点开 PDF 地址证明：pdf.js 在 CSP 下跑起来、画成 canvas（不是 <object> / <iframe>）
  await block.getByTestId('doc-ADDRESS_PROOF').click();
  await expect(viewer.locator('canvas.kyc-pdf-page')).toHaveCount(1, { timeout: 15_000 });
  await expect(viewer.locator('iframe, object, embed')).toHaveCount(0);
  await expect(viewer.getByTestId('doc-error')).toHaveCount(0);
  await page.getByRole('dialog').getByRole('button', { name: 'Close' }).click();
  await expect(viewer).toHaveCount(0);

  // ⑤ 按项驳回自拍（原因必填，选"看不清"）
  await page.getByRole('button', { name: /^驳\s?回$/ }).click();
  await page.getByTestId('reject-items').getByRole('checkbox', { name: '自拍' }).check();
  await page.getByRole('combobox', { name: '自拍的原因' }).click();
  await page.locator('.ant-select-item-option', { hasText: '看不清' }).click();
  await page.getByRole('button', { name: '确认驳回' }).click();
  await expect(page.getByTestId('done')).toHaveText('已驳回');
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${a.app};`)).toBe('REJECTED');
  expect(sql(`SELECT CONCAT(item, ':', reason_code) FROM kyc_reject_item WHERE application_id = ${a.app};`)).toBe('SELFIE:UNREADABLE');

  // ⑥ 客户用门户接口只补自拍
  const re = await a.portal.post('/api/portal/kyc', { multipart: { selfie: { name: 's2.png', mimeType: 'image/png', buffer: png(240, 240, [180, 120, 200]) } } });
  expect(re.status(), await re.text()).toBe(200);
  const app2 = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${a.cond} AND a.version_no = 2;`);
  const approval2 = sql(`SELECT approval_no FROM approval WHERE type = 'KYC' AND ref_id = '${app2}';`);

  // ⑦ K1 在界面上领取新单、看到"已驳回 1 次"、通过
  await page.goto('/admin/approvals?tab=all');
  await page.getByRole('link', { name: approval2, exact: true }).click();
  await expect(page.getByTestId('kyc-block')).toContainText('第 2 次提交，已驳回 1 次');
  await page.getByRole('button', { name: '领取这张单' }).click();
  await expect(page.getByTestId('claim-until')).toBeVisible();
  await page.getByRole('button', { name: /^通\s?过$/ }).click();
  await page.getByRole('dialog').getByRole('button', { name: /^通\s?过$/ }).click();
  await expect(page.getByTestId('done')).toHaveText('已通过');
  expect(sql(`SELECT status FROM kyc_application WHERE id = ${app2};`)).toBe('APPROVED');
  await expect.poll(async () => (await mailsTo(a.email)).filter((m) => m.text.includes('认证已通过') || m.text.includes('Verification approved')).length, { timeout: 30_000 }).toBe(1);
  await a.portal.dispose();
  await b.portal.dispose();
});
