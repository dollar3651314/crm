import { act, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn, type Handler } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { ALERTS_CHANGED_EVENT } from './homeTodos';
import { POLL_MS, type AlertView } from './AlertRecipientPage';

vi.setConfig({ testTimeout: 20_000 });

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

const URL = '/api/admin/alert-recipients';
/** 超管：XT-04（提醒邮箱 ★）、XT-06（通知模板）、XT-08（审计日志） */
const SA = { ...ME, name: '超管S', superAdmin: true, perms: ['XT-04', 'XT-06', 'XT-08'] };

const cat = (key: string, nameZh: string, nameEn: string, emails: AlertView['categories'][number]['emails'] = []) => ({ key, nameZh, nameEn, emails });
const view = (over: Partial<Record<string, AlertView['categories'][number]['emails']>> = {}, securityEmails = ['sec1@example.test', 'sec2@example.test']): AlertView => ({
  categories: [
    cat('MT5', 'MT5 异常', 'MT5 alerts', over.MT5 ?? [{ id: 1, email: 'ops@example.test', testStatus: 'SENT' }, { id: 2, email: 'ops2@example.test', testStatus: 'FAILED' }]),
    cat('RECON', '对账差异', 'Reconciliation differences', over.RECON ?? [{ id: 3, email: 'fin@example.test', testStatus: 'PENDING' }]),
    cat('UNK', '资金单状态不明', 'Unclear funding status', over.UNK ?? []),
    cat('NORULE', '未配返佣的成交', 'Trades without a rebate rule', over.NORULE ?? []),
    cat('PAYOUT', '出金付款异常', 'Payout failures', over.PAYOUT ?? []),
    cat('SIG', 'TopUP 回调验签失败', 'TopUP callback signature failures', over.SIG ?? []),
  ],
  securityEmails,
  emailMax: 254,
});

/** 列表 + 增删改：DELETE / POST 的回应按 handlers 给，默认成功 */
function stub(v: () => AlertView, extra: Record<string, Handler> = {}) {
  return loggedIn({ [URL]: (init) => (init?.method === 'POST' ? json({ id: 9, testStatus: 'PENDING' }) : json(v())), ...extra }, SA);
}
const posts = (f: ReturnType<typeof loggedIn>, url: string) => f.mock.calls.filter(([u, init]) => u === url && (init as RequestInit | undefined)?.method === 'POST');
const deletes = (f: ReturnType<typeof loggedIn>) => f.mock.calls.filter(([, init]) => (init as RequestInit | undefined)?.method === 'DELETE');

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

test('R-08-12 入口和列表：有 XT-04 点"设置"先进提醒邮箱（原型的第一个标签），标签顺序 提醒邮箱 / 通知模板 / 审计日志；6 类固定顺序；空着的类标"还没填，这类提醒发不出去"；测试邮件状态三种；安全类提醒写明发给谁、不在这里配', async () => {
  stub(() => view(), { '/api/admin/mail-templates': () => json({ items: [] }) });
  renderAt('/settings');
  const card = await screen.findByTestId('alert-card', {}, LONG);
  const tabs = screen.getByRole('tablist');
  expect(within(tabs).getAllByRole('tab').map((x) => x.textContent)).toEqual(['提醒邮箱', '通知模板', '审计日志']);
  expect(within(tabs).getByRole('tab', { name: '提醒邮箱' })).toHaveAttribute('aria-selected', 'true');
  // 页头说明照原型设置页"改动都记入审计日志。"，不借用通知模板页的说明
  expect(screen.getByText('改动都记入审计日志。', { exact: true })).toBeInTheDocument();
  const rows = within(card).getAllByTestId(/^ar-[A-Z0-9]+$/);
  expect(rows.map((r) => r.getAttribute('data-testid'))).toEqual(['ar-MT5', 'ar-RECON', 'ar-UNK', 'ar-NORULE', 'ar-PAYOUT', 'ar-SIG']);
  expect(within(rows[0]).getByText('MT5 异常')).toBeInTheDocument();
  expect(within(rows[0]).queryByTestId('ar-empty')).toBeNull();
  for (const r of rows.slice(2)) expect(within(r).getByTestId('ar-empty')).toHaveTextContent('还没填，这类提醒发不出去');
  expect(within(rows[0]).getAllByTestId('test-status').map((x) => x.textContent)).toEqual(['测试邮件已发', '测试邮件发送失败']);
  expect(within(rows[1]).getByTestId('test-status')).toHaveTextContent('测试邮件发送中');
  // 发送失败的才有"重发测试邮件"
  expect(within(rows[0]).getAllByRole('button', { name: '重发测试邮件' })).toHaveLength(1);
  expect(within(rows[1]).queryByRole('button', { name: '重发测试邮件' })).toBeNull();
  expect(screen.getByTestId('alert-security')).toHaveTextContent('安全类提醒固定发给 sec1@example.test、sec2@example.test，不在这里配（服务器上的 SECURITY_ALERT_EMAILS）。');
});

test('没有 XT-04：设置页没有"提醒邮箱"标签；直接输网址"没有权限"，不调提醒邮箱接口；只有 XT-06 的人点"设置"照旧进通知模板', async () => {
  const f = loggedIn({ '/api/admin/mail-templates': () => json({ items: [] }) }, { ...ME, perms: ['XT-06', 'XT-08'] });
  const r = renderAt('/settings/alert-recipients');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  r.unmount();
  renderAt('/settings');
  const tabs = await screen.findByRole('tablist', {}, LONG);
  expect(within(tabs).getAllByRole('tab').map((x) => x.textContent)).toEqual(['通知模板', '审计日志']);
  expect(within(tabs).getByRole('tab', { name: '通知模板' })).toHaveAttribute('aria-selected', 'true');
  expect(f.mock.calls.some(([u]) => String(u).startsWith(URL))).toBe(false);
});

test('AC-08-07 R-08-12 格式不对当场提示、不发请求：空的、没有 @、只有 ops@、带空格、全角字、和已有的重复（不分大小写）；刚好 254 个字符能加，255 个不能', async () => {
  const f = stub(() => view());
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const row = await screen.findByTestId('ar-MT5', {}, LONG);
  const input = within(row).getByRole('textbox', { name: '给"MT5 异常"加邮箱' });
  const add = within(row).getByRole('button', { name: '添加' });
  const err = () => within(row).getByTestId('ar-err-MT5');
  await user.click(add);
  expect(err()).toHaveTextContent('请填邮箱');
  for (const bad of ['ops@', 'ops.example.test', 'a b@example.test', 'ａ@example.test', 'a@example']) {
    await user.clear(input);
    await user.type(input, bad);
    await user.click(add);
    expect(err()).toHaveTextContent('邮箱格式不对，例：name@example.com');
  }
  await user.clear(input);
  await user.type(input, '  OPS@Example.test ');
  await user.click(add);
  expect(err()).toHaveTextContent('这个邮箱已经在这一类里了');
  const long255 = `${'a'.repeat(64)}@${'b'.repeat(186)}.com`;
  expect(long255).toHaveLength(255);
  await user.clear(input);
  await user.click(input);
  await user.paste(long255);
  await user.click(add);
  expect(err()).toHaveTextContent('邮箱最多 254 个字符（现在 255 个）');
  expect(posts(f, URL)).toHaveLength(0);
  const long254 = `${'a'.repeat(64)}@${'b'.repeat(185)}.com`;
  expect(long254).toHaveLength(254);
  await user.clear(input);
  await user.click(input);
  await user.paste(long254);
  await user.click(add);
  await waitFor(() => expect(bodyOf(f, URL)).toEqual([{ category: 'MT5', email: long254 }]));
});

test('AC-08-03 R-08-12 / E-32 添加：发去首尾空格的邮箱；成功后提示"会收到一封测试邮件"、清空输入框、重取列表，并通知首页待办重取', async () => {
  let v = view();
  const f = stub(() => v);
  const heard = vi.fn();
  window.addEventListener(ALERTS_CHANGED_EVENT, heard);
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const row = await screen.findByTestId('ar-UNK', {}, LONG);
  const input = within(row).getByRole('textbox', { name: '给"资金单状态不明"加邮箱' });
  await user.type(input, '  Fund.Ops@Example.test ');
  v = view({ UNK: [{ id: 9, email: 'fund.ops@example.test', testStatus: 'PENDING' }] });
  await user.click(within(row).getByRole('button', { name: '添加' }));
  expect(await screen.findByTestId('alert-done', {}, LONG)).toHaveTextContent('已保存；fund.ops@example.test 会收到一封测试邮件');
  expect(bodyOf(f, URL)).toEqual([{ category: 'UNK', email: 'Fund.Ops@Example.test' }]);
  expect(input).toHaveValue('');
  const row2 = screen.getByTestId('ar-UNK');
  expect(within(row2).getByText('fund.ops@example.test')).toBeInTheDocument();
  expect(within(row2).queryByTestId('ar-empty')).toBeNull();
  expect(heard).toHaveBeenCalledTimes(1);
  window.removeEventListener(ALERTS_CHANGED_EVENT, heard);
});

test('添加被后端拒（409 DUPLICATE、400 EMAIL_INVALID）：就近显示 i18n 的话（不显示后端的中文 message），输入框留着', async () => {
  let resp: () => Response = () => apiError(409, 'DUPLICATE', '这个邮箱已经在这一类里了');
  loggedIn({ [URL]: (init) => (init?.method === 'POST' ? resp() : json(view())) }, SA);
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const row = await screen.findByTestId('ar-SIG', {}, LONG);
  const input = within(row).getByRole('textbox', { name: '给"TopUP 回调验签失败"加邮箱' });
  await user.type(input, 'x@example.test');
  await user.click(within(row).getByRole('button', { name: '添加' }));
  expect(await within(row).findByTestId('ar-err-SIG', {}, LONG)).toHaveTextContent('这个邮箱已经在这一类里了');
  expect(input).toHaveValue('x@example.test');
  resp = () => apiError(400, 'EMAIL_INVALID', '后端的话：邮箱最多 254 个字符');
  await user.click(within(row).getByRole('button', { name: '添加' }));
  await waitFor(() => expect(within(row).getByTestId('ar-err-SIG')).toHaveTextContent('邮箱格式不对，例：name@example.com'));
  expect(within(row).getByTestId('ar-err-SIG')).not.toHaveTextContent('后端的话');
  expect(screen.queryByTestId('alert-done')).toBeNull();
});

test('英文界面：后端回 400 EMAIL_INVALID（message 是中文）时显示英文提示，不冒中文（D4-3 第 2 轮 🟢7）', async () => {
  await i18n.changeLanguage('en');
  try {
    loggedIn({ [URL]: (init) => (init?.method === 'POST' ? apiError(400, 'EMAIL_INVALID', '邮箱格式不对，例：name@example.com') : json(view())) }, SA);
    const user = setupUser();
    renderAt('/settings/alert-recipients');
    const row = await screen.findByTestId('ar-SIG', {}, LONG);
    await user.type(within(row).getByRole('textbox'), 'x@example.test');
    await user.click(within(row).getByRole('button', { name: 'Add' }));
    await waitFor(() => expect(within(row).getByTestId('ar-err-SIG')).toHaveTextContent('Invalid email address, e.g. name@example.com'));
    expect(within(row).getByTestId('ar-err-SIG').textContent).not.toMatch(/[\u4e00-\u9fff]/);
  } finally {
    await i18n.changeLanguage('zh-CN');
  }
});

test('AC-08-56 每类至少留 1 个：只剩 1 个时点 × 直接提示"每类至少留 1 个邮箱"、不发请求；有 2 个时先二次确认再删，删完提示、重取列表、通知首页', async () => {
  let v = view();
  const f = stub(() => v, { [`${URL}/2`]: () => json({ ok: true }) });
  const heard = vi.fn();
  window.addEventListener(ALERTS_CHANGED_EVENT, heard);
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const recon = await screen.findByTestId('ar-RECON', {}, LONG);
  await user.click(within(recon).getByRole('button', { name: '删掉 fin@example.test' }));
  expect(within(recon).getByTestId('ar-err-RECON')).toHaveTextContent('每类至少留 1 个邮箱');
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(deletes(f)).toHaveLength(0);

  const mt5 = screen.getByTestId('ar-MT5');
  await user.click(within(mt5).getByRole('button', { name: '删掉 ops2@example.test' }));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('删掉这个提醒邮箱？');
  expect(dialog).toHaveTextContent('删掉后 ops2@example.test 不再收到"MT5 异常"提醒。');
  // 取消：不发请求
  await user.click(within(dialog).getByRole('button', { name: '取 消' }));
  expect(deletes(f)).toHaveLength(0);
  await user.click(within(mt5).getByRole('button', { name: '删掉 ops2@example.test' }));
  v = view({ MT5: [{ id: 1, email: 'ops@example.test', testStatus: 'SENT' }] });
  const d2 = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(d2).getByRole('button', { name: '删 掉' }));
  expect(await screen.findByTestId('alert-done', {}, LONG)).toHaveTextContent('已删掉 ops2@example.test，已记审计日志');
  expect(deletes(f).map(([u]) => u)).toEqual([`${URL}/2`]);
  await waitFor(() => expect(within(screen.getByTestId('ar-MT5')).queryByText('ops2@example.test')).toBeNull());
  expect(heard).toHaveBeenCalledTimes(1);
  window.removeEventListener(ALERTS_CHANGED_EVENT, heard);
});

test('AC-08-56 并发删到最后一个：后端 409 LAST_ONE 时就近提示"每类至少留 1 个邮箱"并重取列表', async () => {
  let listCalls = 0;
  loggedIn({ [URL]: () => (listCalls++, json(view())), [`${URL}/1`]: () => apiError(409, 'LAST_ONE', '每类至少留 1 个邮箱') }, SA);
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const mt5 = await screen.findByTestId('ar-MT5', {}, LONG);
  const before = listCalls;
  await user.click(within(mt5).getByRole('button', { name: '删掉 ops@example.test' }));
  await user.click(within(await screen.findByRole('dialog', {}, LONG)).getByRole('button', { name: '删 掉' }));
  expect(await within(mt5).findByTestId('ar-err-MT5', {}, LONG)).toHaveTextContent('每类至少留 1 个邮箱');
  expect(listCalls).toBeGreaterThan(before);
  expect(screen.queryByTestId('alert-done')).toBeNull();
});

test('AC-08-08 R-08-12 发送失败可重发：点"重发测试邮件"发 POST …/2/retry，提示已重发并重取', async () => {
  let v = view();
  const f = stub(() => v, { [`${URL}/2/retry`]: () => json({ testStatus: 'PENDING' }) });
  const user = setupUser();
  renderAt('/settings/alert-recipients');
  const mt5 = await screen.findByTestId('ar-MT5', {}, LONG);
  v = view({ MT5: [{ id: 1, email: 'ops@example.test', testStatus: 'SENT' }, { id: 2, email: 'ops2@example.test', testStatus: 'PENDING' }] });
  await user.click(within(mt5).getByRole('button', { name: '重发测试邮件' }));
  expect(await screen.findByTestId('alert-done', {}, LONG)).toHaveTextContent('已重发测试邮件到 ops2@example.test');
  expect(bodyOf(f, `${URL}/2/retry`)).toEqual([{}]);
  await waitFor(() => expect(within(screen.getByTestId('ar-MT5')).queryByRole('button', { name: '重发测试邮件' })).toBeNull());
});

test('E-32 测试邮件发送中：每 5 秒重取一次，直到有结果（已发）就不再取', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  let status: 'PENDING' | 'SENT' = 'PENDING';
  let calls = 0;
  loggedIn({ [URL]: () => (calls++, json(view({ MT5: [{ id: 1, email: 'ops@example.test', testStatus: status }], RECON: [{ id: 3, email: 'fin@example.test', testStatus: 'SENT' }] }))) }, SA);
  renderAt('/settings/alert-recipients');
  const mt5 = await screen.findByTestId('ar-MT5', {}, LONG);
  expect(within(mt5).getByTestId('test-status')).toHaveTextContent('测试邮件发送中');
  const c0 = calls;
  status = 'SENT';
  await act(async () => {
    await vi.advanceTimersByTimeAsync(POLL_MS);
  });
  await waitFor(() => expect(within(screen.getByTestId('ar-MT5')).getByTestId('test-status')).toHaveTextContent('测试邮件已发'));
  expect(calls).toBe(c0 + 1);
  await act(async () => {
    await vi.advanceTimersByTimeAsync(POLL_MS * 3);
  });
  expect(calls).toBe(c0 + 1);
});

test('英文界面：类别名、空着的提示、安全类说明都是英文；没填安全提醒邮箱时写明"现在没填"', async () => {
  await i18n.changeLanguage('en');
  stub(() => view({}, []));
  renderAt('/settings/alert-recipients');
  const card = await screen.findByTestId('alert-card', {}, LONG);
  expect(within(card).getByText('Payout failures')).toBeInTheDocument();
  expect(within(screen.getByTestId('ar-SIG')).getByTestId('ar-empty')).toHaveTextContent('Not set yet: these alerts cannot be sent');
  expect(screen.getByTestId('alert-security')).toHaveTextContent('SECURITY_ALERT_EMAILS on the server (not set yet)');
  expect(within(screen.getByTestId('ar-MT5')).getByRole('textbox', { name: 'Add an address to "MT5 alerts"' })).toBeInTheDocument();
});
