import { expect, test } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 第 2 批 B2 主路径（Amos 2026-12-14"先把主流程走通"）：注册 → 登录 → 提交 KYC → 后台领取、看审核页和原图、驳回自拍 → 门户只补自拍 → 后台通过 → 客户收到结果。
// 门户认证页、后台审核页的前端还没交付，全部用接口驱动，请求都经 Nginx（本机 8081 → web 容器 → crm-app）。证件文件不留 trace。
test.use({ trace: 'off' });

const PASSWORD = 'Portal-e2e-pass-9';

/** 指定大小的"JPEG"：开头是 JPEG 的魔数（FF D8 FF E0），后面随机字节（crm-app 只按开头判类型） */
function jpeg(size: number): Buffer {
  const b = randomBytes(size);
  b[0] = 0xff;
  b[1] = 0xd8;
  b[2] = 0xff;
  b[3] = 0xe0;
  return b;
}

/** 注册一个新客户，返回邮箱；request 自己带着会话 Cookie */
async function register(request: import('@playwright/test').APIRequestContext, tag: string): Promise<string> {
  const email = `e2e-${tag}-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const sent = await request.post('/api/portal/auth/code', { data: { email, purpose: 'register' } });
  expect(sent.status(), await sent.text()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await request.post('/api/portal/auth/register', {
    data: { email, code, password: PASSWORD, country: 'TH', name: '端到端' },
  });
  expect(reg.status(), await reg.text()).toBe(200);
  return email;
}

const SELFIE_BYTES = 20 * 1024;
const ADDR_BYTES = 30 * 1024;

function kycForm(front: Buffer, back: Buffer) {
  return {
    docType: 'ID_CARD',
    docNo: `E2E${randomBytes(6).toString('hex').toUpperCase()}`,
    expiry: '2035-12-31',
    birthDate: '1990-01-01',
    country: 'TH',
    nationality: 'TH',
    // B2：姓名、地址、手机必填；协议在 KYC 提交时签（D1，版本 v1）；自拍、地址证明必传（各一张小图，SELFIE_BYTES / ADDR_BYTES）
    fullName: '端到端',
    address: '1 Test Road, Bangkok',
    phone: '+66812345678',
    terms: 'v1',
    risk: 'v1',
    front: { name: 'front.jpg', mimeType: 'image/jpeg', buffer: front },
    back: { name: 'back.jpg', mimeType: 'image/jpeg', buffer: back },
    selfie: { name: 'selfie.jpg', mimeType: 'image/jpeg', buffer: jpeg(SELFIE_BYTES) },
    addressProof: { name: 'addr.jpg', mimeType: 'image/jpeg', buffer: jpeg(ADDR_BYTES) },
  };
}

test.beforeEach(() => resetRateLimits());

test('AC-02-01 主路径（接口驱动，经 Nginx）：注册 → 登录 → 提交 → 驳回自拍 → 只补自拍、其余沿用 → 通过，客户收到驳回和通过的信，居住国家回写', async ({ playwright }) => {
  // ① 门户：注册，再用新的会话登录（注册不再要协议，D1）
  const reg = await playwright.request.newContext();
  const email = await register(reg, 'main');
  await reg.dispose();
  const portal = await playwright.request.newContext();
  const login = await portal.post('/api/portal/auth/login', { data: { email, password: PASSWORD } });
  expect(login.status(), await login.text()).toBe(200);
  const cond = `c.email_lc = '${email.toLowerCase()}'`;
  expect(sql(`SELECT COUNT(*) FROM customer_agreement g JOIN customer c ON c.id = g.customer_id WHERE ${cond};`)).toBe('0');

  // ② 提交 KYC：全套（身份证正反、自拍、地址证明、姓名 / 地址 / 手机、协议），居住国家填 VN
  const before = await (await portal.get('/api/portal/kyc')).json();
  expect(before.status).toBe('NONE');
  expect(before.agreementsNeeded).toBe(true);
  const form = { ...kycForm(jpeg(4000), jpeg(5000)), country: 'VN' };
  const sub = await portal.post('/api/portal/kyc', { multipart: form, timeout: 60_000 });
  expect(sub.status(), await sub.text()).toBe(200);
  expect(await sub.json()).toEqual({ status: 'SUBMITTED' });
  expect(sql(`SELECT COUNT(*) FROM customer_agreement g JOIN customer c ON c.id = g.customer_id WHERE ${cond};`)).toBe('2');
  const app1 = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond};`);
  const approval1 = sql(`SELECT id FROM approval WHERE type = 'KYC' AND ref_id = '${app1}';`);

  // ③ 后台：客服登录（密码 + 2FA），领取，看审核页（G8）和一张原图
  const staff = seedStaff('E2E 审核员', 'cs');
  const admin = await playwright.request.newContext();
  const step = await admin.post('/api/admin/auth/login', { data: { email: staff.email, password: E2E_PASSWORD } });
  expect(step.status(), await step.text()).toBe(200);
  const t = await admin.post('/api/admin/auth/totp', { data: { ticket: (await step.json()).ticket, code: totp(staff.secret) } });
  expect(t.status(), await t.text()).toBe(200);
  expect((await admin.post(`/api/admin/approvals/${approval1}/claim`)).status()).toBe(200);
  const review = await (await admin.get(`/api/admin/kyc/${app1}`)).json();
  expect(review.docs.map((d: { kind: string }) => d.kind)).toEqual(['ID_FRONT', 'ID_BACK', 'SELFIE', 'ADDRESS_PROOF']);
  expect(review.fullName).toBe('端到端');
  expect(review.phone).toBe('+66812345678');
  expect(review.rejectCount).toBe(0);
  const selfieDoc = review.docs.find((d: { kind: string }) => d.kind === 'SELFIE');
  expect(selfieDoc.size).toBe(SELFIE_BYTES);
  const img = await admin.get(`/api/admin/kyc/${app1}/doc/${selfieDoc.docId}`);
  expect(img.status()).toBe(200);
  expect((await img.body()).length).toBe(SELFIE_BYTES);

  // ④ 驳回自拍（原因码按清单；总原因后端生成）
  const rej = await admin.post(`/api/admin/kyc/approvals/${approval1}/reject`, { data: { items: [{ item: 'SELFIE', reasonCode: 'UNREADABLE' }] } });
  expect(rej.status(), await rej.text()).toBe(200);
  await expect.poll(async () => (await mailsTo(email)).filter((m) => m.text.includes('自拍：看不清') && m.text.includes('Selfie: Unreadable')).length, { timeout: 30_000 }).toBe(1);
  const afterReject = await (await portal.get('/api/portal/kyc')).json();
  expect(afterReject.status).toBe('REJECTED');
  expect(afterReject.canEdit).toBe(true);
  expect(afterReject.openItems).toEqual(['SELFIE']);
  expect(afterReject.agreementsNeeded).toBe(false);

  // ⑤ 门户：只补自拍；传了没被驳回的先 400、不留单
  const extra = await portal.post('/api/portal/kyc', { multipart: { selfie: { name: 's.jpg', mimeType: 'image/jpeg', buffer: jpeg(SELFIE_BYTES) }, front: form.front } });
  expect(extra.status()).toBe(400);
  expect((await extra.json()).code).toBe('KYC_ITEM_NOT_REJECTED');
  const re = await portal.post('/api/portal/kyc', { multipart: { selfie: { name: 's2.jpg', mimeType: 'image/jpeg', buffer: jpeg(SELFIE_BYTES + 1) } } });
  expect(re.status(), await re.text()).toBe(200);
  const app2 = sql(`SELECT a.id FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond} AND a.version_no = 2;`);
  expect(sql(`SELECT COUNT(DISTINCT doc_no_enc) FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE ${cond};`)).toBe('1');
  // 其余三张沿用 v1 的同一行 kyc_doc，自拍是新的
  expect(sql(`SELECT GROUP_CONCAT(u2.kind ORDER BY u2.kind) FROM kyc_doc_use u2 JOIN kyc_doc_use u1 ON u1.application_id = ${app1} AND u1.kind = u2.kind AND u1.doc_id = u2.doc_id WHERE u2.application_id = ${app2};`)).toBe('ADDRESS_PROOF,ID_BACK,ID_FRONT');

  // ⑥ 后台通过；客户收到通过的信，居住国家回写成 VN
  const approval2 = sql(`SELECT id FROM approval WHERE type = 'KYC' AND ref_id = '${app2}';`);
  expect((await admin.post(`/api/admin/approvals/${approval2}/claim`)).status()).toBe(200);
  const review2 = await (await admin.get(`/api/admin/kyc/${app2}`)).json();
  expect(review2.rejectCount).toBe(1);
  expect(review2.docs.find((d: { kind: string }) => d.kind === 'SELFIE').size).toBe(SELFIE_BYTES + 1);
  const ok = await admin.post(`/api/admin/approvals/${approval2}/approve`);
  expect(ok.status(), await ok.text()).toBe(200);
  const done = await (await portal.get('/api/portal/kyc')).json();
  expect(done.status).toBe('APPROVED');
  expect(done.canEdit).toBe(false);
  expect(sql(`SELECT country_code FROM customer c WHERE ${cond};`)).toBe('VN');
  await expect.poll(async () => (await mailsTo(email)).filter((m) => m.text.includes('认证已通过') || m.text.includes('Verification approved')).length, { timeout: 30_000 }).toBe(1);
  // 站内信：驳回 E-06、通过 E-05 各一条（注册时另有别的站内信，不数）
  expect(sql(`SELECT GROUP_CONCAT(n.event ORDER BY n.event) FROM customer_notice n JOIN customer c ON c.id = n.customer_id WHERE ${cond} AND n.event IN ('E-05', 'E-06');`)).toBe('E-05,E-06');
  await portal.dispose();
  await admin.dispose();
});
