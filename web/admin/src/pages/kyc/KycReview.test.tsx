import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../../Providers';
import { App } from '../../App';
import i18n from '../../i18n';
import { ME, apiError, bodyOf, json, loggedIn, type Handler } from '../../testsupport/api';
import { LONG, setupUser } from '../../testsupport/user';
import { PDF_OPTIONS, renderPdf, type PdfLib } from './pdfRender';

vi.setConfig({ testTimeout: 20_000 });

/** 客服：审批中心查看 + KYC 审核 + 看证件 */
const K1 = { ...ME, name: '客服K1', perms: ['SP-01', 'SP-02', 'KH-03'] };

const detail = (over: object = {}) => ({
  id: 9,
  no: 'APR-2026-0009',
  type: 'KYC',
  typeName: { zh: 'KYC 认证', en: 'KYC' },
  summary: 'KYC 认证 v1（C8M3QZ7KD2X6）',
  initiatorType: 'CUSTOMER',
  initiatorName: '客户',
  createdAt: '2026-12-14 10:00:00',
  status: 'CLAIMED',
  claimedByName: '客服K1',
  claimedByMe: true,
  due: { state: 'NORMAL', seconds: 86400, deadline: '2026-12-15 10:00:00' },
  finishedAt: null,
  canAct: true,
  refId: '31',
  resultReason: null,
  canWithdraw: false,
  suspends: [],
  history: [],
  claimMinutes: 30,
  claimUntil: '2026-12-14 10:30:00',
  isTest: false,
  ...over,
});

const review = (over: object = {}) => ({
  applicationId: 31,
  customerId: 5,
  customerNo: 'C8M3QZ7KD2X6',
  customerName: null,
  version: 1,
  status: 'SUBMITTED',
  docType: 'ID_CARD',
  last4: '1234',
  expiry: '2035-12-31',
  residenceCountry: 'TH',
  nationality: 'TH',
  rejectItems: [],
  duplicateSuspected: false,
  duplicateCustomerNo: null,
  nationalityExcluded: null,
  approvalNo: 'APR-2026-0009',
  claimedByName: '客服K1',
  fullName: '端到端',
  address: '1 Test Road',
  phone: '+66812345678',
  docs: [
    { docId: 101, kind: 'ID_FRONT', contentType: 'image/jpeg', size: 1000 },
    { docId: 102, kind: 'ID_BACK', contentType: 'image/jpeg', size: 1000 },
    { docId: 103, kind: 'SELFIE', contentType: 'image/jpeg', size: 1000 },
    { docId: 104, kind: 'ADDRESS_PROOF', contentType: 'application/pdf', size: 1000 },
  ],
  rejectCount: 0,
  ...over,
});

const routes = (extra: Record<string, Handler> = {}) => ({
  '/api/admin/approvals/badge': () => json({ n: 0, mine: 1 }),
  '/api/admin/approvals/9': () => json(detail()),
  '/api/admin/kyc/31': () => json(review()),
  ...extra,
});

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('AC-36-01 AC-36-07 KYC 审核块：资料、证件只显示后 4 位、客户号分段；打开详情不取证件，点开才取（每次记审计由后端做）', async () => {
  const f = loggedIn(routes({ '/api/admin/kyc/31/doc/101': () => new Response(new Blob(['x'], { type: 'image/jpeg' }), { headers: { 'Content-Type': 'image/jpeg' } }) }), K1);
  // jsdom 没有 createObjectURL / revokeObjectURL：用例里补上、结束时删掉
  const revoked = vi.fn();
  Object.assign(URL, { createObjectURL: vi.fn(() => 'blob:fake'), revokeObjectURL: revoked });
  renderAt('/approvals/9');
  const block = await screen.findByTestId('kyc-block', {}, LONG);
  expect(within(block).getByTestId('kyc-last4')).toHaveTextContent('****1234');
  expect(within(block).getByTestId('kyc-customer-no')).toHaveTextContent('C8M3 QZ7K D2X6');
  expect(block).toHaveTextContent('端到端');
  expect(f.mock.calls.some(([u]) => String(u).includes('/doc/'))).toBe(false);
  const user = setupUser();
  await user.click(within(block).getByTestId('doc-ID_FRONT'));
  expect(await screen.findByTestId('doc-img')).toHaveAttribute('src', 'blob:fake');
  expect(screen.getByTestId('watermark')).toHaveTextContent('内部资料 · 客服K1');
  // 没有下载按钮、链接
  expect(within(screen.getByTestId('doc-viewer')).queryByRole('link')).toBeNull();
  expect(f.mock.calls.filter(([u]) => String(u) === '/api/admin/kyc/31/doc/101')).toHaveLength(1);
  expect(localStorage.length).toBe(0);
  await user.click(screen.getByRole('button', { name: /close|关闭/i }));
  await waitFor(() => expect(revoked).toHaveBeenCalledWith('blob:fake'));
  delete (URL as { createObjectURL?: unknown }).createObjectURL;
  delete (URL as { revokeObjectURL?: unknown }).revokeObjectURL;
});

test('看图：类型不在白名单不显示；403 提示缺 KH-03；没有 KH-03 证件位是灰的', async () => {
  loggedIn(
    routes({
      '/api/admin/kyc/31/doc/101': () => new Response('<svg/>', { headers: { 'Content-Type': 'image/svg+xml' } }),
      '/api/admin/kyc/31/doc/102': () => apiError(403, 'FORBIDDEN'),
    }),
    K1,
  );
  renderAt('/approvals/9');
  const user = setupUser();
  await user.click(await screen.findByTestId('doc-ID_FRONT', {}, LONG));
  expect(await screen.findByTestId('doc-error')).toHaveTextContent('文件类型不对，不显示');
  expect(screen.queryByTestId('doc-img')).toBeNull();
  await user.click(screen.getByRole('button', { name: /close|关闭/i }));
  await user.click(screen.getByTestId('doc-ID_BACK'));
  await waitFor(() => expect(screen.getByTestId('doc-error')).toHaveTextContent('你没有查看证件的权限（KH-03）'));
});

test('没有 KH-03：证件位不能点、写明原因；没有 SP-02：KYC 块提示没有审核权限', async () => {
  loggedIn(routes(), { ...K1, perms: ['SP-01', 'SP-02'] });
  const { unmount } = renderAt('/approvals/9');
  expect(await screen.findByTestId('doc-ID_FRONT', {}, LONG)).toBeDisabled();
  expect(screen.getByTestId('kyc-docs')).toHaveTextContent('你没有查看证件的权限（KH-03）');
  unmount();
  loggedIn(routes(), { ...K1, perms: ['SP-01'] });
  renderAt('/approvals/9');
  expect(await screen.findByTestId('kyc-no-perm', {}, LONG)).toHaveTextContent('你没有 KYC 审核权限');
});

test('AC-02-55 驳回框：只列这种证件有的项；一次列全"至少勾一项 / 每项都要选原因 / 其他要写说明"，不发请求；填好后按项提交', async () => {
  const f = loggedIn(routes({ '/api/admin/kyc/approvals/9/reject': () => json({ ok: true }) }), K1);
  renderAt('/approvals/9');
  const user = setupUser();
  await screen.findByTestId('kyc-block', {}, LONG);
  await user.click(screen.getByRole('button', { name: /驳\s?回/ }));
  const items = await screen.findByTestId('reject-items');
  expect(within(items).queryByTestId('rej-PASSPORT')).toBeNull();
  expect(within(items).getByTestId('rej-ID_FRONT')).toBeInTheDocument();
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  expect(await screen.findByTestId('reject-error')).toHaveTextContent('至少勾一项');
  await user.click(within(items).getByRole('checkbox', { name: '自拍' }));
  await user.click(within(items).getByRole('checkbox', { name: '地址证明' }));
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  expect(screen.getByTestId('reject-error')).toHaveTextContent('每项都要选原因');
  // 自拍选"其他"、不写说明；地址证明不选原因：两条一起列
  await user.click(screen.getByRole('combobox', { name: '自拍的原因' }));
  await user.click(await screen.findByTitle('其他'));
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  const err = screen.getByTestId('reject-error');
  expect(err).toHaveTextContent('每项都要选原因');
  expect(err).toHaveTextContent('选了"其他"要写补充说明');
  expect(bodyOf(f, '/api/admin/kyc/approvals/9/reject')).toHaveLength(0);
  await user.type(screen.getByRole('textbox', { name: '自拍的补充说明' }), '脸被遮住');
  await user.click(screen.getByRole('combobox', { name: '地址证明的原因' }));
  const opts = await screen.findAllByTitle('看不清');
  await user.click(opts[opts.length - 1]);
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  await waitFor(() => expect(bodyOf(f, '/api/admin/kyc/approvals/9/reject')).toHaveLength(1));
  expect(bodyOf(f, '/api/admin/kyc/approvals/9/reject')[0]).toEqual({
    items: [
      { item: 'SELFIE', reasonCode: 'OTHER', reasonText: '脸被遮住' },
      { item: 'ADDRESS_PROOF', reasonCode: 'UNREADABLE', reasonText: null },
    ],
  });
  expect(await screen.findByTestId('done')).toHaveTextContent('已驳回');
});

test('crm-regression-fix-b#1 第 9 项：驳回框的校验提示跟着勾选实时变——勾上一项"至少勾一项"马上消失，填齐了整条提示消失；打开时不先报错；重开清空', async () => {
  loggedIn(routes({ '/api/admin/kyc/approvals/9/reject': () => json({ ok: true }) }), K1);
  renderAt('/approvals/9');
  const user = setupUser();
  await screen.findByTestId('kyc-block', {}, LONG);
  await user.click(screen.getByRole('button', { name: /驳\s?回/ }));
  const items = await screen.findByTestId('reject-items');
  expect(screen.queryByTestId('reject-error')).toBeNull();
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  expect(await screen.findByTestId('reject-error')).toHaveTextContent('至少勾一项');
  await user.click(within(items).getByRole('checkbox', { name: '自拍' }));
  // 不再点"确认驳回"：至少勾一项已经满足，提示换成还差的那条
  expect(screen.getByTestId('reject-error')).not.toHaveTextContent('至少勾一项');
  expect(screen.getByTestId('reject-error')).toHaveTextContent('每项都要选原因');
  await user.click(screen.getByRole('combobox', { name: '自拍的原因' }));
  await user.click(await screen.findByTitle('看不清'));
  await waitFor(() => expect(screen.queryByTestId('reject-error')).toBeNull());
  // 取消勾选：又回到"至少勾一项"
  await user.click(within(items).getByRole('checkbox', { name: '自拍' }));
  expect(screen.getByTestId('reject-error')).toHaveTextContent('至少勾一项');
});

test('驳回 409 CLAIM_EXPIRED：提示已被释放、页面刷新；再驳回就锁时提示', async () => {
  let n = 0;
  loggedIn(
    routes({
      '/api/admin/approvals/9': () => json(detail()),
      '/api/admin/kyc/31': () => json(review({ rejectCount: 2 })),
      '/api/admin/kyc/approvals/9/reject': () => {
        n++;
        return apiError(409, 'CLAIM_EXPIRED');
      },
    }),
    K1,
  );
  renderAt('/approvals/9');
  const user = setupUser();
  await screen.findByTestId('kyc-block', {}, LONG);
  expect(screen.getByTestId('kyc-block')).toHaveTextContent('已驳回 2 次：再驳回，客户门户将关闭补件');
  await user.click(screen.getByRole('button', { name: /驳\s?回/ }));
  expect(await screen.findByTestId('lock-warn')).toBeInTheDocument();
  await user.click(within(screen.getByTestId('reject-items')).getByRole('checkbox', { name: '自拍' }));
  await user.click(screen.getByRole('combobox', { name: '自拍的原因' }));
  await user.click(await screen.findByTitle('看不清'));
  await user.click(screen.getByRole('button', { name: '确认驳回' }));
  expect(await screen.findByTestId('reject-error')).toHaveTextContent('已被释放，请重新领取');
  expect(n).toBe(1);
});

test('AC-02-06 AC-37-05 疑似重复、证件国家在名单：红字照常可审', async () => {
  loggedIn(routes({ '/api/admin/kyc/31': () => json(review({ duplicateSuspected: true, duplicateCustomerNo: 'ABCD1234EFGH', nationalityExcluded: 'KP' })) }), K1);
  renderAt('/approvals/9');
  expect(await screen.findByTestId('kyc-dup', {}, LONG)).toHaveTextContent('客户号 ABCD 1234 EFGH 已用同一证件认证');
  expect(screen.getByTestId('kyc-nat')).toHaveTextContent('证件国家在不接受名单里（KP）');
  expect(screen.getByRole('button', { name: /通\s?过/ })).toBeEnabled();
});

test('AC-16-52 批量领取：逐张写跳过原因', async () => {
  const row = (id: number, no: string) => ({ ...detail({ id, no, status: 'PENDING', claimedByMe: false, claimedByName: null }) });
  loggedIn(
    {
      '/api/admin/approvals/badge': () => json({ n: 2, mine: 2 }),
      '/api/admin/approvals?tab=mine&span=30d': () => json({ rows: [row(1, 'APR-A'), row(2, 'APR-B')], types: [], limit: 500, claimMinutes: 30, canCreateTest: false }),
      '/api/admin/approvals/claim-batch': () => json({ claimed: 1, skipped: 1, items: [{ id: 1, code: 'OK' }, { id: 2, code: 'ALREADY_CLAIMED' }] }),
    },
    K1,
  );
  renderAt('/approvals');
  const user = setupUser();
  const table = await screen.findByRole('table', {}, LONG);
  for (const cb of within(table).getAllByRole('checkbox').slice(1)) await user.click(cb);
  await user.click(screen.getAllByRole('button', { name: /批量领取|领取/ })[0]);
  const done = await screen.findByTestId('done');
  expect(within(done).getByTestId('batch-skips')).toHaveTextContent('APR-B 跳过：别人已领取');
});

test('pdf.js 以 isEvalSupported:false、enableXfa:false 调用，不画注释层，只画前 10 页；读不出走错误提示', async () => {
  const pages: number[] = [];
  const renders: Array<{ annotationMode?: number }> = [];
  const getDocument = vi.fn(() => ({
    promise: Promise.resolve({
      numPages: 25,
      getPage: (n: number) => {
        pages.push(n);
        return Promise.resolve({ getViewport: () => ({ width: 10, height: 10 }), render: (o: { annotationMode?: number }) => (renders.push(o), { promise: Promise.resolve(), cancel: () => {} }) });
      },
      destroy: () => Promise.resolve(),
    }),
    destroy: () => Promise.resolve(),
  }));
  HTMLCanvasElement.prototype.getContext = vi.fn(() => ({}) as CanvasRenderingContext2D) as never;
  const lib = Promise.resolve({ GlobalWorkerOptions: { workerPort: null }, getDocument } as unknown as PdfLib);
  const box = document.createElement('div');
  const onError = vi.fn();
  renderPdf(new ArrayBuffer(4), box, onError, lib);
  await waitFor(() => expect(pages).toHaveLength(10));
  expect(getDocument.mock.calls[0]).toEqual([expect.objectContaining({ isEvalSupported: false, enableXfa: false })]);
  expect(PDF_OPTIONS).toMatchObject({ isEvalSupported: false, enableXfa: false });
  expect(box.querySelectorAll('canvas')).toHaveLength(10);
  // 不画注释层（链接、表单）：annotationMode 0 = DISABLE
  expect(renders.map((o) => o.annotationMode)).toEqual(Array(10).fill(0));
  expect(onError).not.toHaveBeenCalled();
  const bad = Promise.resolve({ GlobalWorkerOptions: { workerPort: null }, getDocument: () => ({ promise: Promise.reject(new Error('bad pdf')), destroy: () => Promise.resolve() }) } as unknown as PdfLib);
  renderPdf(new ArrayBuffer(4), document.createElement('div'), onError, bad);
  await waitFor(() => expect(onError).toHaveBeenCalled());
});
