import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import { ME, mockApi, type Reply } from '../test/mockApi';
import { estimate } from '../kycUpload';
import { isAdult, serverTimeText } from './KycPage';

// 认证页表单项多、antd 样式多，jsdom 里每条要几秒
vi.setConfig({ testTimeout: 30000 });

/** 假 XHR：记下每次提交的 FormData，由用例决定什么时候回、回什么 */
class FakeXhr {
  static all: FakeXhr[] = [];
  upload: { onprogress: ((e: { lengthComputable: boolean; loaded: number; total: number }) => void) | null } = { onprogress: null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;
  status = 0;
  responseText = '';
  method = '';
  url = '';
  form: FormData | null = null;
  open(m: string, u: string) {
    this.method = m;
    this.url = u;
  }
  send(f: FormData) {
    this.form = f;
    FakeXhr.all.push(this);
  }
  abort() {
    this.onabort?.();
  }
  reply(status: number, body: unknown = {}) {
    this.status = status;
    this.responseText = JSON.stringify(body);
    this.onload?.();
  }
}

const PNG = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 0];
const png = (name: string, size = 0) => new File([new Uint8Array(size > 0 ? size : PNG.length).map((_, i) => PNG[i] ?? 0)], name, { type: 'image/png' });

const NONE = {
  status: 'NONE',
  canEdit: true,
  agreementsNeeded: true,
  agreementVersions: { TERMS: 'v1', RISK: 'v1' },
  openItems: ['ID_FRONT', 'ID_BACK', 'SELFIE', 'ADDRESS_PROOF', 'PROFILE'],
};
const REJECTED = {
  status: 'REJECTED',
  canEdit: true,
  locked: false,
  version: 1,
  docType: 'ID_CARD',
  last4: '7188',
  agreementsNeeded: false,
  agreementVersions: { TERMS: 'v1', RISK: 'v1' },
  openItems: ['SELFIE'],
  rejectItems: [{ item: 'SELFIE', reasonCode: 'UNREADABLE', reasonText: '光线太暗' }],
};

function backend(kyc: Reply | (() => { body: unknown })) {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/portal/auth/config': { body: { excludedCountries: ['KP'], codeExpireMinutes: 5, resendSeconds: 60 } },
    'GET /api/ping': { body: { serverDay: '2026-12-10', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': kyc,
  });
}

function renderKyc() {
  return render(
    <Providers>
      <MemoryRouter initialEntries={['/kyc']}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
}

async function pickCountry(label: string, name: string) {
  const sel = screen.getByRole('combobox', { name: label });
  fireEvent.mouseDown(sel);
  fireEvent.change(sel, { target: { value: name } });
  const opts = await screen.findAllByTitle(new RegExp(`^${name}`));
  await userEvent.click(opts[opts.length - 1]);
}

async function fillProfile(birth = '1990-01-01') {
  await screen.findByTestId('step-profile');
  fireEvent.change(screen.getByLabelText('姓名'), { target: { value: 'Rina Test' } });
  fireEvent.change(screen.getByLabelText('出生日期'), { target: { value: birth } });
  await pickCountry('国籍', '泰国');
  fireEvent.change(screen.getByLabelText('居住地址'), { target: { value: '1 Test Road, Bangkok' } });
  fireEvent.change(screen.getByLabelText('手机'), { target: { value: '+66 812345678' } });
  fireEvent.change(screen.getByLabelText('证件号'), { target: { value: 'AB123456789' } });
  fireEvent.change(screen.getByLabelText('证件有效期'), { target: { value: '2035-12-31' } });
}

const next = () => userEvent.click(screen.getByRole('button', { name: '下一步' }));

beforeEach(() => {
  FakeXhr.all = [];
  vi.stubGlobal('XMLHttpRequest', FakeXhr);
});

test('AC-02-01 新提交：资料 → 协议 → 4 个证件位 → 确认，一次 multipart 带全部字段和文件；成功后显示审核中', async () => {
  let kyc: unknown = NONE;
  backend(() => ({ body: kyc }));
  renderKyc();
  await fillProfile();
  await next();
  await screen.findByTestId('step-agree');
  await next();
  expect(screen.getByTestId('agree-error')).toHaveTextContent('请先阅读并勾选条款和风险揭示');
  await userEvent.click(screen.getByLabelText('我已阅读并同意《客户协议》（v1）'));
  await userEvent.click(screen.getByLabelText('我已阅读并了解《风险揭示》（v1）'));
  await next();
  await screen.findByTestId('step-files');
  for (const [k, name] of [['ID_FRONT', 'f.png'], ['ID_BACK', 'b.png'], ['SELFIE', 's.png'], ['ADDRESS_PROOF', 'a.png']]) {
    await userEvent.upload(screen.getByTestId(`file-${k}`), png(name));
  }
  await next();
  await screen.findByTestId('step-confirm');
  await userEvent.click(screen.getByTestId('kyc-submit'));
  expect(FakeXhr.all).toHaveLength(1);
  const x = FakeXhr.all[0];
  expect([x.method, x.url]).toEqual(['POST', '/api/portal/kyc']);
  const f = x.form!;
  expect(Object.fromEntries(['fullName', 'birthDate', 'nationality', 'country', 'address', 'phone', 'docType', 'docNo', 'expiry', 'terms', 'risk'].map((k) => [k, f.get(k)]))).toEqual({
    fullName: 'Rina Test',
    birthDate: '1990-01-01',
    nationality: 'TH',
    country: 'SG',
    address: '1 Test Road, Bangkok',
    phone: '+66 812345678',
    docType: 'ID_CARD',
    docNo: 'AB123456789',
    expiry: '2035-12-31',
    terms: 'v1',
    risk: 'v1',
  });
  expect(['front', 'back', 'selfie', 'addressProof', 'passport'].map((k) => (f.get(k) as File | null)?.name ?? null)).toEqual(['f.png', 'b.png', 's.png', 'a.png', null]);
  kyc = { ...NONE, status: 'SUBMITTED', canEdit: false, submittedAtUtc: '2026-12-10T06:00:00' };
  await act(async () => x.reply(200, { status: 'SUBMITTED' }));
  const pending = await screen.findByTestId('kyc-pending');
  expect(pending).toHaveTextContent('已提交 2026-12-10 08:00');
  expect(pending).toHaveTextContent('审核中');
});

/** 浏览器后退 / 前进：在路由里拿 navigate，用例调 hist.go(-1) / hist.go(1)；顺便记下当前地址 */
const hist: { go: (n: number) => void; path: string } = { go: () => {}, path: '' };
function HistoryProbe() {
  const nav = useNavigate();
  const loc = useLocation();
  hist.go = (n) => nav(n);
  hist.path = loc.pathname;
  return null;
}

test('crm-regression-fix-b#1 第 9 项：KYC 步骤进浏览器历史——后退回上一步、资料还在，不离开 /kyc；前进回到后一步；回前面改了内容不能前进跳过校验；填过就挂离开提醒', async () => {
  backend({ body: NONE });
  render(
    <Providers>
      <MemoryRouter initialEntries={['/home', '/kyc']} initialIndex={1}>
        <HistoryProbe />
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
  const add = vi.spyOn(window, 'addEventListener');
  await fillProfile();
  expect(add.mock.calls.some(([type]) => type === 'beforeunload')).toBe(true);
  await next();
  await screen.findByTestId('step-agree');
  await act(async () => hist.go(-1));
  expect(await screen.findByTestId('step-profile')).toBeInTheDocument();
  expect(hist.path).toBe('/kyc');
  expect(screen.getByLabelText('姓名')).toHaveValue('Rina Test');
  expect(screen.getByLabelText('证件号')).toHaveValue('AB123456789');
  await act(async () => hist.go(1));
  expect(await screen.findByTestId('step-agree')).toBeInTheDocument();
  // 页面上的"上一步"也是回上一条历史
  await userEvent.click(screen.getByRole('button', { name: '上一步' }));
  expect(await screen.findByTestId('step-profile')).toBeInTheDocument();
  // 回前面把姓名清空：浏览器"前进"不能跳到协议步，留在资料步；点下一步照常校验
  fireEvent.change(screen.getByLabelText('姓名'), { target: { value: '' } });
  await act(async () => hist.go(1));
  expect(screen.getByTestId('step-profile')).toBeInTheDocument();
  expect(screen.queryByTestId('step-agree')).toBeNull();
  await next();
  expect(screen.getByTestId('step-profile')).toBeInTheDocument();
  add.mockRestore();
});

test('crm-regression-fix-b#1 第 9 项：打开时历史里停在后面的步骤（刷新后资料没了）从第 1 步开始', async () => {
  backend({ body: NONE });
  render(
    <Providers>
      <MemoryRouter initialEntries={[{ pathname: '/kyc', state: { kycStep: 2 } }]}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
  expect(await screen.findByTestId('step-profile')).toBeInTheDocument();
  expect(screen.queryByTestId('step-files')).toBeNull();
});

test('AC-02-01 被驳回：写出驳回原因和"已通过不用重传"的项，只开放自拍；补件只传自拍，不带资料和协议', async () => {
  backend({ body: REJECTED });
  renderKyc();
  const rej = await screen.findByTestId('kyc-rejected');
  expect(within(rej).getByTestId('kyc-reasons')).toHaveTextContent('自拍：看不清 · 光线太暗');
  expect(within(rej).getByTestId('kyc-accepted')).toHaveTextContent('已通过，不用重传：证件正面、证件反面、地址证明、个人资料');
  expect(screen.queryByTestId('step-profile')).toBeNull();
  await screen.findByTestId('step-files');
  expect(screen.getAllByTestId(/^file-/).map((e) => e.dataset.testid)).toEqual(['file-SELFIE']);
  await next();
  expect(screen.getByTestId('step-files')).toHaveTextContent('请选择文件');
  await userEvent.upload(screen.getByTestId('file-SELFIE'), png('s2.png'));
  await next();
  await userEvent.click(await screen.findByTestId('kyc-submit'));
  const keys = [...FakeXhr.all[0].form!.keys()];
  expect(keys).toEqual(['selfie']);
});

test('AC-02-53 审核中只读、没有提交按钮；AC-02-07 已锁只写联系客服；已认证写通过时间', async () => {
  backend({ body: { ...NONE, status: 'SUBMITTED', canEdit: false, submittedAtUtc: '2026-12-10T06:00:00' } });
  const a = renderKyc();
  expect(await screen.findByTestId('kyc-pending')).toBeInTheDocument();
  expect(screen.queryByTestId('kyc-form')).toBeNull();
  expect(screen.queryByTestId('kyc-submit')).toBeNull();
  a.unmount();
  backend({ body: { ...REJECTED, locked: true, canEdit: false } });
  const b = renderKyc();
  expect(await screen.findByTestId('kyc-locked')).toHaveTextContent('已经驳回 3 次，补件入口已关闭，请联系客服 support@example.invalid');
  expect(screen.queryByTestId('kyc-form')).toBeNull();
  b.unmount();
  backend({ body: { ...REJECTED, status: 'APPROVED', canEdit: false, decidedAtUtc: '2026-12-10T07:30:00' } });
  renderKyc();
  expect(await screen.findByTestId('kyc-approved')).toHaveTextContent('已认证 · 2026-12-10 09:30 通过');
});

test('AC-37-01 未满 18（按服务器日）、AC-37-02 证件过期、AC-37-04 居住国家在名单：提示、不能下一步', async () => {
  backend({ body: NONE });
  renderKyc();
  await fillProfile('2008-12-11');
  fireEvent.change(screen.getByLabelText('证件有效期'), { target: { value: '2026-12-09' } });
  await next();
  expect(await screen.findByText('未满 18 岁不能认证')).toBeInTheDocument();
  expect(await screen.findByText('证件已过期')).toBeInTheDocument();
  expect(screen.getByTestId('step-profile')).toBeInTheDocument();
  await pickCountry('居住国家', '朝鲜');
  expect(screen.getAllByText('暂不对你所在的国家和地区提供服务').length).toBeGreaterThan(0);
  expect(screen.getByRole('button', { name: '下一步' })).toBeDisabled();
  expect(isAdult('2008-12-10', '2026-12-10')).toBe(true);
  expect(isAdult('2008-12-11', '2026-12-10')).toBe(false);
});

test('AC-02-04 / AC-37-03 选 11 MB 或 .heic：上传前提示、不能下一步；AC-37-07 护照只有 1 个证件图位', async () => {
  backend({ body: NONE });
  renderKyc();
  await fillProfile();
  await userEvent.click(screen.getByLabelText('护照'));
  await next();
  await userEvent.click(await screen.findByLabelText('我已阅读并同意《客户协议》（v1）'));
  await userEvent.click(screen.getByLabelText('我已阅读并了解《风险揭示》（v1）'));
  await next();
  await screen.findByTestId('step-files');
  expect(screen.getAllByTestId(/^file-/).map((e) => e.dataset.testid)).toEqual(['file-PASSPORT', 'file-SELFIE', 'file-ADDRESS_PROOF']);
  await userEvent.upload(screen.getByTestId('file-PASSPORT'), png('big.png', 11 * 1024 * 1024));
  expect(await screen.findByText('文件 11.0 MB，超过 10 MB 上限')).toBeInTheDocument();
  // 浏览器的 accept 拦不住"所有文件"里选的 .heic：不按 accept 过滤，看页面自己的判断
  const anyFile = userEvent.setup({ applyAccept: false });
  await anyFile.upload(screen.getByTestId('file-SELFIE'), new File([new Uint8Array([0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70])], 'me.heic', { type: 'image/heic' }));
  expect(await screen.findByText('只支持 JPG、PNG、PDF')).toBeInTheDocument();
  await anyFile.upload(screen.getByTestId('file-ADDRESS_PROOF'), new File([new Uint8Array([0x89, 0x50])], 'fake.png', { type: 'image/png' }));
  await waitFor(() => expect(screen.getAllByText('只支持 JPG、PNG、PDF')).toHaveLength(2));
  await next();
  expect(screen.getByTestId('step-files')).toBeInTheDocument();
  expect(FakeXhr.all).toHaveLength(0);
});

test('AC-02-58 双击只发 1 个请求；进度和预估；408 / 断开后文件还在、按钮变"重新提交"；取消也保留', async () => {
  backend({ body: REJECTED });
  renderKyc();
  await screen.findByTestId('step-files');
  await userEvent.upload(screen.getByTestId('file-SELFIE'), png('s2.png'));
  await next();
  const btn = await screen.findByTestId('kyc-submit');
  await userEvent.dblClick(btn);
  expect(FakeXhr.all).toHaveLength(1);
  await act(async () => FakeXhr.all[0].reply(503, { code: 'BUSY' }));
  // 两次点击落在同一轮渲染之前（按钮还没变成"加载中"）：也只发一个请求
  const again = await screen.findByRole('button', { name: '重新提交' });
  act(() => {
    again.click();
    again.click();
  });
  expect(FakeXhr.all).toHaveLength(2);
  FakeXhr.all.shift();
  await act(async () => FakeXhr.all[0].upload.onprogress?.({ lengthComputable: true, loaded: 10, total: 100 }));
  expect(screen.getByTestId('upload-progress')).toHaveTextContent('已传 10%');
  await act(async () => FakeXhr.all[0].reply(408, { code: 'UPLOAD_TOO_SLOW' }));
  expect(await screen.findByTestId('submit-error')).toHaveTextContent('上传太慢或超过 300 秒被中断。你选的文件还在');
  await userEvent.click(screen.getByRole('button', { name: '重新提交' }));
  expect(FakeXhr.all).toHaveLength(2);
  expect((FakeXhr.all[1].form!.get('selfie') as File).name).toBe('s2.png');
  await act(async () => FakeXhr.all[1].onerror?.());
  expect(await screen.findByTestId('submit-error')).toHaveTextContent('你选的文件还在');
  await userEvent.click(screen.getByRole('button', { name: '重新提交' }));
  await userEvent.click(screen.getByRole('button', { name: /^取\s?消$/ }));
  expect(await screen.findByTestId('submit-error')).toHaveTextContent('已取消，你选的文件还在');
  await userEvent.click(screen.getByRole('button', { name: '重新提交' }));
  await act(async () => FakeXhr.all[3].reply(409, { code: 'UPLOAD_IN_PROGRESS' }));
  expect(await screen.findByTestId('submit-error')).toHaveTextContent('你有一次提交还在上传');
});

test('预估：1 秒内不估；按目前速度算剩余秒数，超过 300 秒标慢；时间按服务器偏移显示', () => {
  expect(estimate(10, 100, 500)).toEqual({ pct: 10, secondsLeft: null, slow: false });
  expect(estimate(50, 100, 10_000)).toEqual({ pct: 50, secondsLeft: 10, slow: false });
  expect(estimate(10, 100, 20_000)).toEqual({ pct: 10, secondsLeft: 180, slow: false }); // 20 + 180 = 200 秒，300 秒以内（120 秒时是慢）
  expect(estimate(10, 100, 40_000)).toEqual({ pct: 10, secondsLeft: 360, slow: true });
  expect(serverTimeText('2026-12-14T23:30:00', 2)).toBe('2026-12-15 01:30');
  expect(serverTimeText('2026-12-14T23:30:00', null)).toBe('2026-12-14 23:30 UTC');
  expect(serverTimeText(null, 2)).toBe('—');
});
