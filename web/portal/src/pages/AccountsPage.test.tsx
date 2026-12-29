import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { AppRoutes } from '../App';
import i18n from '../i18n';
import { ME, mockApi, type Call, type Reply } from '../test/mockApi';
import { atLimit, mt5PasswordProblem, needsMarginConfirm, openBlocked, pendingLeverage, slotsInUse, withinTier, type AccountsView } from '../accounts';

// 交易账号页（第 2 批门户：开户 B2-3、改杠杆 B2-4、改 MT5 密码 CU-08）。只测门户这一半：页面怎么显示、发什么请求、什么时候不发；
// 开户 / 改杠杆的后端状态机（不明、重查、转人工、重发）由 crm-app 的 MtOpenDbTest、MtLeverageDbTest、MtRecoveryJobsTest 管。
vi.setConfig({ testTimeout: 30000 });

const APPROVED = { status: 'APPROVED', canEdit: false, decidedAtUtc: '2026-12-15T08:00:00' };
const TYPES = { body: { items: [{ code: 'STANDARD', nameZh: '标准账户', nameEn: 'Standard', tiers: [100, 200, 500, 1000] }] } };
const ACC = (login: number, extra: Record<string, unknown> = {}) => ({
  login,
  type: 'STANDARD',
  typeNameZh: '标准账户',
  typeNameEn: 'Standard',
  leverage: 100,
  balance: 1234.5,
  credit: 0,
  status: 'ACTIVE',
  openedAt: '2026-12-15T08:00:00',
  equity: 1234.5,
  positions: 0,
  liveAt: '2026-12-16T08:00:00',
  ...extra,
});
const VIEW = (v: Partial<AccountsView> = {}) => ({ body: { accounts: [], orders: [], paused: false, serverName: null, ...v } });

function backend(routes: Record<string, Reply> = {}, kyc: Reply = { body: APPROVED }): Call[] {
  return mockApi({
    'GET /api/portal/auth/me': { body: ME },
    'GET /api/ping': { body: { serverDay: '2026-12-16', serverOffsetHours: 2 } },
    'GET /api/portal/kyc': kyc,
    'GET /api/portal/accounts': VIEW(),
    'GET /api/portal/accounts/types': TYPES,
    'GET /api/portal/leverage': { body: { orders: [] } },
    ...routes,
  });
}

function renderAt(path = '/accounts') {
  return render(
    <Providers>
      <MemoryRouter initialEntries={[path]}>
        <AppRoutes />
      </MemoryRouter>
    </Providers>,
  );
}

const posts = (calls: Call[], path: string) => calls.filter((c) => c.method === 'POST' && c.path === path);

beforeEach(async () => {
  localStorage.clear();
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => vi.unstubAllGlobals());

test('crm-mt5-sync-guard#1 同步时 MT5 里找不到的账号（unsynced）：余额、信用写"未同步 / 取不到"，不写旧值；正常账号照常写余额', async () => {
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(8000007, { balance: null, credit: null, unsynced: true, equity: null, positions: null }), ACC(8000008, { unsynced: false })] as AccountsView['accounts'] }),
  });
  renderAt();
  const gone = await screen.findByTestId('acc-8000007', {}, { timeout: 10000 });
  expect(within(gone).getByTestId('acc-balance')).toHaveTextContent('未同步 / 取不到');
  expect(within(gone).getByTestId('acc-credit')).toHaveTextContent('未同步 / 取不到');
  const ok = screen.getByTestId('acc-8000008');
  expect(within(ok).getByTestId('acc-balance')).toHaveTextContent('1,234.50');
  expect(within(ok).getByTestId('acc-credit')).toHaveTextContent('0.00');
  await i18n.changeLanguage('en');
  await waitFor(() => expect(within(screen.getByTestId('acc-8000007')).getByTestId('acc-balance')).toHaveTextContent('Not synced / unavailable'));
});

test('AC-03-04 没认证：引导去认证，不读账号、不发开户请求', async () => {
  const calls = backend({}, { body: { status: 'NONE', canEdit: true } });
  renderAt();
  expect(await screen.findByTestId('acc-need-kyc')).toHaveTextContent('认证通过后才能开户');
  await userEvent.click(screen.getByRole('button', { name: '去认证' }));
  expect(await screen.findByRole('heading', { level: 1, name: '身份认证' })).toBeInTheDocument();
  expect(calls.some((c) => c.path.startsWith('/api/portal/accounts'))).toBe(false);
});

test('AC-03-03 开户（门户一半）：选类型、杠杆档 → 提交 {type, leverage}，成功只显示登录号、引导设主密码；设好后只提示不回显，页面上没有 MT5 组名', async () => {
  let opened = false;
  const calls = backend({
    'GET /api/portal/accounts': () => VIEW(opened ? { accounts: [ACC(5100001)], orders: [{ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status: 'DONE', login: 5100001, createdAt: '2026-12-16T08:00:00' }] } : {}),
    'POST /api/portal/accounts': () => {
      opened = true;
      return { body: { status: 'DONE', login: 5100001, message: '开户成功' } };
    },
    'POST /api/portal/accounts/5100001/password': { body: { ok: true, message: '密码已修改' } },
  });
  renderAt();
  expect(await screen.findByTestId('acc-none')).toHaveTextContent('还没有 MT5 账号');
  await userEvent.click(screen.getByTestId('acc-open'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByText('1:200', { exact: true })); // 按钮样式的单选，点文字
  await userEvent.click(within(dlg).getByTestId('open-submit'));
  expect(await screen.findByTestId('acc-new-login')).toHaveTextContent('5100001');
  expect(posts(calls, '/api/portal/accounts').map((c) => c.body)).toEqual([{ type: 'STANDARD', leverage: 200 }]);
  expect(await screen.findByTestId('acc-5100001')).toHaveTextContent('标准账户');
  expect(document.body.textContent).not.toMatch(/real\\|standard\b/);

  // 设主密码：两次一样、合规 → 发 type=main；成功后提示里没有密码，输入框清空
  const card = screen.getByTestId('acc-open-done');
  await userEvent.type(within(card).getByLabelText('新的主密码'), 'Abc12345');
  await userEvent.type(within(card).getByLabelText('再输一次'), 'Abc12345');
  await userEvent.click(within(card).getByTestId('pwd-submit'));
  await waitFor(() => expect(posts(calls, '/api/portal/accounts/5100001/password')).toHaveLength(1));
  expect(posts(calls, '/api/portal/accounts/5100001/password')[0].body).toEqual({ type: 'main', password: 'Abc12345' });
  expect(await screen.findByText('MT5 5100001 的主密码已修改，请用新密码登录 MT5')).toBeInTheDocument();
  expect(document.body.textContent).not.toContain('Abc12345');
});

test('AC-03-09 设密码 abc12：前端拦下，不发改密码请求；全角、空格也拦', async () => {
  const calls = backend({ 'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100002)] }) });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-pwd-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByText('只读密码', { exact: true }));
  await userEvent.type(within(dlg).getByLabelText('新的只读密码'), 'abc12');
  await userEvent.type(within(dlg).getByLabelText('再输一次'), 'abc12');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  expect(await within(dlg).findByText('要 8～16 位')).toBeInTheDocument();
  expect(calls.filter((c) => c.path.endsWith('/password'))).toHaveLength(0);
  expect(mt5PasswordProblem('abc12')).toBe('length');
  expect(mt5PasswordProblem('abcdefgh')).toBe('mix');
  expect(mt5PasswordProblem('Abc 12345')).toBe('chars');
  expect(mt5PasswordProblem('Abc12345密')).toBe('chars');
  expect(mt5PasswordProblem('Abc1234567890123')).toBeNull();
  expect(mt5PasswordProblem('Abc12345678901234')).toBe('length');
});

test('AC-03-09 改只读密码：MT5 拒绝时显示"密码没有改"，没改成（502）显示可以再试，都不回显密码', async () => {
  let n = 0;
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100003)] }),
    'POST /api/portal/accounts/5100003/password': () =>
      ++n === 1 ? { status: 400, body: { code: 'PASSWORD_REJECTED', message: '密码不符合 MT5 的要求' } } : { status: 502, body: { code: 'PASSWORD_CHANGE_FAILED', message: 'x' } },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-pwd-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.type(within(dlg).getByLabelText('新的主密码'), 'Good1234');
  await userEvent.type(within(dlg).getByLabelText('再输一次'), 'Good1234');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  expect(await within(dlg).findByTestId('pwd-error')).toHaveTextContent('密码不符合 MT5 的要求，密码没有改');
  await userEvent.click(within(dlg).getByTestId('pwd-submit'));
  await waitFor(() => expect(within(dlg).getByTestId('pwd-error')).toHaveTextContent('暂时没改成，密码没变，请稍后再试'));
  expect(document.body.textContent).not.toContain('Good1234');
});

test('AC-03-05 已有 5 个：按钮灰、提示上限；名额含还没结论的开户单，已停用的不算', async () => {
  const accounts = [1, 2, 3, 4].map((i) => ACC(5100010 + i));
  const v = { accounts: [...accounts, ACC(5100019, { status: 'DISABLED' })], orders: [{ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status: 'MANUAL', login: 5100020, createdAt: null }], paused: false, serverName: null };
  expect(slotsInUse(v)).toBe(5);
  expect(atLimit(v)).toBe(true);
  expect(atLimit({ ...v, orders: [] })).toBe(false);
  backend({ 'GET /api/portal/accounts': { body: { ...v, orders: [], accounts: [...accounts, ACC(5100015)] } } });
  renderAt();
  expect(await screen.findByTestId('acc-limit')).toHaveTextContent('已经有 5 个真实账号（上限）');
  expect(screen.getByTestId('acc-open')).toBeDisabled();
  expect(screen.getByTestId('acc-count')).toHaveTextContent('已开 5 / 5');
});

test('AC-03-05 后端回 ACCOUNT_LIMIT（另一个页面刚开了一个）：弹窗里提示上限并刷新页面', async () => {
  let n = 0;
  const calls = backend({
    'GET /api/portal/accounts': () => VIEW({ accounts: ++n > 1 ? [1, 2, 3, 4, 5].map((i) => ACC(5100030 + i)) : [] }),
    'POST /api/portal/accounts': { status: 409, body: { code: 'ACCOUNT_LIMIT', message: 'x' } },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-open'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByTestId('open-submit'));
  expect(await within(dlg).findByTestId('open-error')).toHaveTextContent('已经有 5 个真实账号（含正在开的），不能再开');
  await waitFor(() => expect(calls.filter((c) => c.method === 'GET' && c.path === '/api/portal/accounts').length).toBeGreaterThanOrEqual(2));
});

test('crm-proto-gap#1 第 4 项：上限按接口回的 accountLimit（后台改成 3），开户被拒按错误里的 limit', async () => {
  const three = [1, 2, 3].map((i) => ACC(5100040 + i));
  expect(atLimit({ ...VIEW({ accounts: three }).body, accountLimit: 3 })).toBe(true);
  expect(atLimit({ ...VIEW({ accounts: three }).body, accountLimit: 0 })).toBe(false); // 读不懂按默认 5
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100041)], accountLimit: 3 }),
    'POST /api/portal/accounts': { status: 409, body: { code: 'ACCOUNT_LIMIT', message: 'x', limit: 3 } },
  });
  renderAt();
  await waitFor(() => expect(screen.getByTestId('acc-count')).toHaveTextContent('已开 1 / 3'));
  await userEvent.click(screen.getByTestId('acc-open'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByTestId('open-submit'));
  expect(await within(dlg).findByTestId('open-error')).toHaveTextContent('已经有 3 个真实账号（含正在开的），不能再开');
});

test('AC-03-06 开户开关关：显示"开户暂停中"，按钮灰，不发开户请求', async () => {
  const calls = backend({ 'GET /api/portal/accounts': VIEW({ paused: true }) });
  renderAt();
  expect(await screen.findByTestId('acc-paused')).toHaveTextContent('开户暂停中');
  expect(screen.getByTestId('acc-open')).toBeDisabled();
  expect(posts(calls, '/api/portal/accounts')).toHaveLength(0);
});

test('AC-03-51 风控禁开新账号：提示"暂不能开户，请联系客服"', async () => {
  backend({ 'POST /api/portal/accounts': { status: 409, body: { code: 'MT_OPEN_BANNED', message: '风控禁止开新账号' } } });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-open'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByTestId('open-submit'));
  expect(await within(dlg).findByTestId('open-error')).toHaveTextContent('暂不能开户，请联系客服');
});

test('AC-03-01 AC-03-53 开户结果不明：页面显示"开户处理中"和预留的登录号，按钮照样能再开（需求 03 第 3.7 节、S-Q17）；转待人工后写"客服会联系你"', async () => {
  let st = 'UNKNOWN';
  const calls = backend({
    'GET /api/portal/accounts': () => VIEW({ orders: [{ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status: st, login: 5100040, createdAt: '2026-12-16T08:00:00' }] }),
    'POST /api/portal/accounts': { body: { status: 'UNKNOWN', login: 5100040 } },
  });
  renderAt();
  expect(await screen.findByTestId('acc-opening')).toHaveTextContent('你的登录号 5100040 已预留');
  // 状态不明时客户再开一个：允许（需求 03 第 3.7 节，S-Q17）；不明的单已经算进名额（acc-count 1 / 5）
  expect(screen.getByTestId('acc-open')).toBeEnabled();
  expect(screen.getByTestId('acc-open')).toHaveTextContent('开 MT5 账号');
  expect(screen.getByTestId('acc-count')).toHaveTextContent('已开 1 / 5');
  expect(within(screen.getByTestId('open-orders')).getByText('处理中')).toBeInTheDocument();
  st = 'MANUAL';
  await userEvent.click(screen.getByTestId('acc-refresh'));
  expect(await screen.findByText('开户处理中，客服会联系你')).toBeInTheDocument();
  expect(within(screen.getByTestId('open-orders')).getByText('待客服核对')).toBeInTheDocument();
  expect(posts(calls, '/api/portal/accounts')).toHaveLength(0);
});

test('AC-03-08 AC-03-52 状态不明期间刷新：只重读列表，不重发开户；查到后账号出现、开户单"已开户"', async () => {
  let found = false;
  const calls = backend({
    'GET /api/portal/accounts': () =>
      VIEW(
        found
          ? { accounts: [ACC(5100041)], orders: [{ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status: 'DONE', login: 5100041, createdAt: null }] }
          : { orders: [{ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status: 'UNKNOWN', login: 5100041, createdAt: null }] },
      ),
  });
  renderAt();
  await screen.findByTestId('acc-opening');
  await userEvent.click(screen.getByTestId('acc-refresh'));
  found = true;
  await userEvent.click(screen.getByTestId('acc-refresh'));
  expect(await screen.findByTestId('acc-5100041')).toBeInTheDocument();
  expect(within(screen.getByTestId('open-orders')).getByText('已开户')).toBeInTheDocument();
  expect(screen.queryByTestId('acc-opening')).toBeNull();
  expect(posts(calls, '/api/portal/accounts')).toHaveLength(0);
});

test('AC-03-02 MT5 拒绝：页面写大白话"开户没有成功…可以重新开户"，按钮还能点', async () => {
  backend({ 'POST /api/portal/accounts': { body: { status: 'REFUSED', login: 5100050 } } });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-open'));
  await userEvent.click(within(await screen.findByRole('dialog')).getByTestId('open-submit'));
  expect(await screen.findByTestId('acc-open-refused')).toHaveTextContent('开户没有成功：交易服务器拒绝了。没有扣任何钱，可以重新开户。');
  expect(screen.getByTestId('acc-open')).toBeEnabled();
});

test('AC-15-51 档内改杠杆（门户一半）：选 1:200 → 写"提交后直接修改"，提交 {login, leverage}，提示"正在改成"，卡片显示处理中、按钮不能再点', async () => {
  let submitted = false;
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100060)] }),
    'GET /api/portal/leverage': () => ({ body: { orders: submitted ? [{ login: 5100060, from: 100, to: 200, status: 'SENDING', createdAt: '2026-12-16T08:00:00', finishedAt: null }] : [] } }),
    'POST /api/portal/leverage': () => {
      submitted = true;
      return { body: { from: 100, to: 200, status: 'PROCESSING', message: '已提交，正在修改' } };
    },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-lev-btn'));
  const dlg = await screen.findByRole('dialog');
  expect(within(dlg).queryByRole('radio', { name: '1:100' })).toBeNull(); // 现在的杠杆不列
  await userEvent.click(within(dlg).getByRole('radio', { name: '1:200' }));
  expect(within(dlg).getByTestId('lev-mode')).toHaveTextContent('在账号类型的档位内：提交后直接修改');
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  expect(await screen.findByText('已提交，正在改成 1:200')).toBeInTheDocument();
  expect(posts(calls, '/api/portal/leverage').map((c) => c.body)).toEqual([{ login: 5100060, leverage: 200 }]);
  const card = await screen.findByTestId('acc-5100060');
  await waitFor(() => expect(within(card).getByTestId('acc-lev-tag')).toHaveTextContent('改杠杆处理中'));
  expect(within(card).getByTestId('acc-lev-btn')).toBeDisabled();
  expect(within(card).getByTestId('acc-leverage')).toHaveTextContent('1:100 → 1:200');
});

test('AC-15-04 AC-15-01 档外改杠杆（门户一半）：选"其他"填 1:300 → 写"要客服审核"，回 PENDING 后卡片"改杠杆审核中"、记录"审核中"', async () => {
  let submitted = false;
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100061)] }),
    'GET /api/portal/leverage': () => ({ body: { orders: submitted ? [{ login: 5100061, from: 100, to: 300, status: 'PENDING', createdAt: '2026-12-16T08:00:00', finishedAt: null }] : [] } }),
    'POST /api/portal/leverage': () => {
      submitted = true;
      return { body: { from: 100, to: 300, status: 'PENDING', message: '已提交，等待审核' } };
    },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-lev-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByRole('radio', { name: '其他杠杆（要客服审核）' }));
  await userEvent.type(within(dlg).getByRole('spinbutton'), '300');
  expect(within(dlg).getByTestId('lev-mode')).toHaveTextContent('超出账号类型的档位：提交后要客服审核');
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  expect(await screen.findByText('已提交审核，客服处理后通知你')).toBeInTheDocument();
  expect(posts(calls, '/api/portal/leverage').map((c) => c.body)).toEqual([{ login: 5100061, leverage: 300 }]);
  const card = await screen.findByTestId('acc-5100061');
  await waitFor(() => expect(within(card).getByTestId('acc-lev-tag')).toHaveTextContent('改杠杆审核中'));
  expect(within(card).getByTestId('acc-lev-btn')).toHaveTextContent('审核中…');
  expect(within(screen.getByTestId('lev-orders')).getByText('审核中')).toBeInTheDocument();
  expect(withinTier([{ code: 'STANDARD', nameZh: '', nameEn: '', tiers: [100, 200] }], 'STANDARD', 300)).toBe(false);
  expect(withinTier([], 'HIDDEN', 300)).toBeNull();
});

test('AC-15-05 已有一笔没结束：按钮灰；另一个页面刚提了一笔时后端回 LEVERAGE_PENDING，提示"已有一笔改杠杆还没结束"', async () => {
  const orders = [
    { login: 5100070, from: 100, to: 200, status: 'UNKNOWN', createdAt: null, finishedAt: null },
    { login: 5100070, from: 50, to: 100, status: 'DONE', createdAt: null, finishedAt: null },
  ];
  expect(pendingLeverage(orders).get(5100070)?.status).toBe('UNKNOWN');
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100070), ACC(5100071)] }),
    'GET /api/portal/leverage': { body: { orders } },
    'POST /api/portal/leverage': { status: 409, body: { code: 'LEVERAGE_PENDING', message: 'x' } },
  });
  renderAt();
  const pend = await screen.findByTestId('acc-5100070');
  expect(within(pend).getByTestId('acc-lev-btn')).toBeDisabled();
  expect(within(pend).getByText('改杠杆正在处理，完成后通知你，不需要再提交。')).toBeInTheDocument();
  await userEvent.click(within(screen.getByTestId('acc-5100071')).getByTestId('acc-lev-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByRole('radio', { name: '1:500' }));
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  expect(await within(dlg).findByTestId('lev-error')).toHaveTextContent('这个账号已有一笔改杠杆还没结束');
});

test('AC-15-06 AC-15-07 改杠杆记录：失败、驳回、待人工、已生效按状态写中文；英文界面也对', async () => {
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100080)] }),
    'GET /api/portal/leverage': {
      body: {
        orders: [
          { login: 5100080, from: 100, to: 200, status: 'MANUAL', createdAt: null, finishedAt: null },
          { login: 5100080, from: 100, to: 300, status: 'REJECTED', createdAt: null, finishedAt: null },
          { login: 5100080, from: 100, to: 500, status: 'REFUSED', createdAt: null, finishedAt: null },
          { login: 5100080, from: 50, to: 100, status: 'DONE', createdAt: null, finishedAt: null },
        ],
      },
    },
  });
  renderAt();
  const list = await screen.findByTestId('lev-orders');
  expect(within(list).getAllByTestId('lev-order').map((r) => r.textContent)).toEqual([
    expect.stringContaining('待客服核对'),
    expect.stringContaining('已驳回'),
    expect.stringContaining('没改成'),
    expect.stringContaining('已生效'),
  ]);
  await i18n.changeLanguage('en');
  await waitFor(() => expect(within(screen.getByTestId('lev-orders')).getByText('Support checking')).toBeInTheDocument());
  expect(screen.getByRole('heading', { level: 1, name: 'MT5 trading accounts' })).toBeInTheDocument();
});

test('读账号失败：页内错误 + 重试', async () => {
  let n = 0;
  backend({ 'GET /api/portal/accounts': () => (++n === 1 ? { status: 500, body: { code: 'X', traceId: 't-1' } } : VIEW({ accounts: [ACC(5100090)] })) });
  renderAt();
  expect(await screen.findByTestId('load-error')).toHaveTextContent('t-1');
  await userEvent.click(screen.getByRole('button', { name: '重试' }));
  expect(await screen.findByTestId('acc-5100090')).toBeInTheDocument();
});

const ORDER = (status: string, extra: Record<string, unknown> = {}) => ({ type: 'STANDARD', typeNameZh: '标准账户', typeNameEn: 'Standard', status, login: 5100100, createdAt: null, ...extra });

test('AC-03-01 开户单还在处理时可以再开一个（需求 03 第 3.7 节、S-Q17）：按钮能点、真的发第二个开户请求；只有暂停或名额满才灰', async () => {
  const v: AccountsView = { accounts: [], orders: [ORDER('UNKNOWN')], paused: false, serverName: null };
  expect(openBlocked(v)).toBe(false);
  expect(openBlocked({ ...v, paused: true })).toBe(true);
  expect(openBlocked({ ...v, orders: [1, 2, 3, 4, 5].map(() => ORDER('SENDING')) })).toBe(true);
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ orders: [ORDER('UNKNOWN')] }),
    'POST /api/portal/accounts': { body: { status: 'DONE', login: 5100101 } },
  });
  renderAt();
  await screen.findByTestId('acc-opening');
  await userEvent.click(screen.getByTestId('acc-open'));
  await userEvent.click(within(await screen.findByRole('dialog')).getByTestId('open-submit'));
  expect(await screen.findByTestId('acc-new-login')).toHaveTextContent('5100101');
  expect(posts(calls, '/api/portal/accounts')).toHaveLength(1);
});

test('AC-03-03 账号卡片：显示服务器名、开户时间（服务器时间）、净值、持仓笔数；取不到净值 / 持仓写"—"，没配服务器名不显示那一行', async () => {
  backend({
    'GET /api/portal/accounts': VIEW({
      serverName: 'Broker-Live',
      accounts: [ACC(5100110, { equity: 1500.25, positions: 2 }), ACC(5100111, { equity: null, positions: null, liveAt: null })],
    }),
  });
  renderAt();
  const a = await screen.findByTestId('acc-5100110');
  expect(within(a).getByTestId('acc-server')).toHaveTextContent('Broker-Live');
  expect(within(a).getByTestId('acc-equity')).toHaveTextContent('1,500.25');
  expect(within(a).getByTestId('acc-positions')).toHaveTextContent('2');
  // 开户时间 2026-12-15 08:00 UTC，服务器 GMT+2 → 10:00
  await waitFor(() => expect(within(a).getByTestId('acc-opened-at')).toHaveTextContent('2026-12-15 10:00'));
  const b = screen.getByTestId('acc-5100111');
  expect(within(b).getByTestId('acc-equity')).toHaveTextContent('—');
  expect(within(b).getByTestId('acc-positions')).toHaveTextContent('—');
});

test('AC-03-03 没配服务器名：卡片上不显示"服务器"这一行', async () => {
  backend({ 'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100112)] }) });
  renderAt();
  const a = await screen.findByTestId('acc-5100112');
  expect(within(a).queryByTestId('acc-server')).toBeNull();
});

test('AC-03-06 交易服务器连不上（后端 paused=true）：显示"开户暂停中"，按钮灰，不发开户请求', async () => {
  const calls = backend({ 'GET /api/portal/accounts': VIEW({ paused: true, accounts: [ACC(5100113, { equity: null, positions: null })] }) });
  renderAt();
  expect(await screen.findByTestId('acc-paused')).toHaveTextContent('开户暂停中');
  expect(screen.getByTestId('acc-open')).toBeDisabled();
  expect(posts(calls, '/api/portal/accounts')).toHaveLength(0);
});

test('AC-03-02 开户单没成功：按原因写大白话（交易服务器拒绝 / 连不上 / 客服作废）', async () => {
  backend({
    'GET /api/portal/accounts': VIEW({
      orders: [ORDER('REFUSED', { failReason: 'MT5_REFUSED' }), ORDER('REFUSED', { failReason: 'GATEWAY' }), ORDER('REFUSED', { failReason: 'VOID' })],
    }),
  });
  renderAt();
  const list = await screen.findByTestId('open-orders');
  const why = within(list).getAllByTestId('open-fail-reason').map((x) => x.textContent);
  expect(why).toEqual([
    expect.stringContaining('交易服务器拒绝了这次开户'),
    expect.stringContaining('暂时连不上交易服务器'),
    expect.stringContaining('客服核对后确认没有开成'),
  ]);
});

test('AC-15-03 有 1 笔持仓：点提交先出"保证金会变化"确认框，取消不发请求；确认后才提交', async () => {
  expect(needsMarginConfirm({ positions: 0 })).toBe(false);
  expect(needsMarginConfirm({ positions: 1 })).toBe(true);
  expect(needsMarginConfirm({ positions: null })).toBe(true);
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100120, { positions: 1 })] }),
    'POST /api/portal/leverage': { body: { from: 100, to: 200, status: 'PROCESSING' } },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-lev-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByRole('radio', { name: '1:200' }));
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  expect((await screen.findAllByText('改杠杆后保证金会变化')).length).toBeGreaterThan(0);
  expect(screen.getByText(/这个账号现在有 1 笔持仓/)).toBeInTheDocument();
  await userEvent.click(screen.getAllByRole('button', { name: /^取\s?消$/ }).pop()!);
  await waitFor(() => expect(screen.queryByText(/这个账号现在有 1 笔持仓/)).toBeNull());
  expect(posts(calls, '/api/portal/leverage')).toHaveLength(0);
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  await userEvent.click(await screen.findByRole('button', { name: '确定提交' }));
  await waitFor(() => expect(posts(calls, '/api/portal/leverage')).toHaveLength(1));
  expect(posts(calls, '/api/portal/leverage')[0].body).toEqual({ login: 5100120, leverage: 200 });
});

test('AC-15-03 读不到持仓（交易服务器连不上）也先确认，确认前不发改杠杆请求', async () => {
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100121, { positions: null, equity: null })] }),
    'POST /api/portal/leverage': { body: { from: 100, to: 200, status: 'PROCESSING' } },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('acc-lev-btn'));
  const dlg = await screen.findByRole('dialog');
  await userEvent.click(within(dlg).getByRole('radio', { name: '1:200' }));
  await userEvent.click(within(dlg).getByTestId('lev-submit'));
  expect(await screen.findByText(/暂时读不到这个账号的持仓/)).toBeInTheDocument();
  expect(posts(calls, '/api/portal/leverage')).toHaveLength(0);
});

test('AC-15-53 a 待审还没人领取：能撤回，确认后发撤回请求并刷新；b 客服已领取：撤回按钮灰，写"客服已在处理"', async () => {
  let withdrawn = false;
  const calls = backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100130), ACC(5100131)] }),
    'GET /api/portal/leverage': () => ({
      body: {
        orders: [
          { login: 5100130, from: 100, to: 1000, status: withdrawn ? 'WITHDRAWN' : 'PENDING', createdAt: null, finishedAt: null, withdrawable: !withdrawn, reviewing: false },
          { login: 5100131, from: 100, to: 300, status: 'PENDING', createdAt: null, finishedAt: null, withdrawable: false, reviewing: true },
        ],
      },
    }),
    'POST /api/portal/leverage/5100130/withdraw': () => {
      withdrawn = true;
      return { body: { ok: true } };
    },
  });
  renderAt();
  const rows = await screen.findAllByTestId('lev-order');
  // b) 已领取
  expect(within(rows[1]).getByTestId('lev-withdraw')).toBeDisabled();
  expect(within(rows[1]).getByTestId('lev-reviewing')).toHaveTextContent('客服已在处理');
  // a) 没人领取：撤回 → 确认框 → 发请求
  await userEvent.click(within(rows[0]).getByTestId('lev-withdraw'));
  expect((await screen.findAllByText('撤回 MT5 5100130 改成 1:1000 的申请？')).length).toBeGreaterThan(0); // 确认框标题（antd 会渲染两处）
  await userEvent.click(screen.getAllByRole('button', { name: /^撤\s?回$/ }).pop()!);
  await waitFor(() => expect(posts(calls, '/api/portal/leverage/5100130/withdraw')).toHaveLength(1));
  expect(await screen.findByText('已撤回，可以重新提交')).toBeInTheDocument();
  await waitFor(() => expect(within(screen.getAllByTestId('lev-order')[0]).getByText('已撤回')).toBeInTheDocument());
  expect(within(screen.getAllByTestId('lev-order')[0]).queryByTestId('lev-withdraw')).toBeNull();
});

test('AC-15-53 b 撤回时客服刚领取（后端 409 NOT_WITHDRAWABLE）：提示"客服已在处理，不能撤回"并刷新', async () => {
  let n = 0;
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100132)] }),
    'GET /api/portal/leverage': () => {
      n++;
      return { body: { orders: [{ login: 5100132, from: 100, to: 1000, status: 'PENDING', createdAt: null, finishedAt: null, withdrawable: n === 1, reviewing: n > 1 }] } };
    },
    'POST /api/portal/leverage/5100132/withdraw': { status: 409, body: { code: 'NOT_WITHDRAWABLE', message: 'x' } },
  });
  renderAt();
  await userEvent.click(await screen.findByTestId('lev-withdraw'));
  await userEvent.click((await screen.findAllByRole('button', { name: /^撤\s?回$/ })).pop()!);
  expect(await screen.findByText('客服已在处理，不能撤回')).toBeInTheDocument();
  await waitFor(() => expect(screen.getByTestId('lev-reviewing')).toBeInTheDocument());
});

test('AC-15-06 AC-15-04 b 改杠杆失败写大白话原因、驳回写客服给的原因', async () => {
  backend({
    'GET /api/portal/accounts': VIEW({ accounts: [ACC(5100140)] }),
    'GET /api/portal/leverage': {
      body: {
        orders: [
          { login: 5100140, from: 100, to: 500, status: 'REFUSED', createdAt: null, finishedAt: null, failReason: 'MT5_REFUSED' },
          { login: 5100140, from: 100, to: 400, status: 'REFUSED', createdAt: null, finishedAt: null, failReason: 'MANUAL' },
          { login: 5100140, from: 100, to: 300, status: 'REJECTED', createdAt: null, finishedAt: null, rejectReason: '近期交易风险较高' },
        ],
      },
    },
  });
  renderAt();
  const list = await screen.findByTestId('lev-orders');
  const fails = within(list).getAllByTestId('lev-fail-reason').map((x) => x.textContent);
  expect(fails).toEqual([expect.stringContaining('交易服务器拒绝了这次修改，杠杆还是 1:100'), expect.stringContaining('客服核对后确认没有改成')]);
  expect(within(list).getByTestId('lev-reject-reason')).toHaveTextContent('驳回原因：近期交易风险较高');
});

test('手机宽度底部标签栏（照原型）：登录后有"底部菜单"五项、当前页高亮（crm-funds-list#1 F：入金换成"资金"，入金 / 划转 / 出金 / 资金记录在"资金"页里；crm-proto-gap#1："认证"换成"消息"，顺序照原型 总览 / 资金 / 账户 / 消息 / 我的）', async () => {
  backend();
  renderAt();
  const bar = await screen.findByRole('navigation', { name: '底部菜单' });
  expect(within(bar).getAllByRole('link').map((a) => a.textContent)).toEqual(['首页', '资金', '交易账号', '消息', '我的']);
  expect(within(bar).getByRole('link', { name: '交易账号' })).toHaveClass('active');
});
