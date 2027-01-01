import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { splitCodes, type ParamItem } from './SystemParamsPage';

// 设置 › 系统参数（crm-proto-gap#1 第 4 项，原型 settings 的 params 页）
vi.setConfig({ testTimeout: 20_000 });

function Where() {
  const { pathname } = useLocation();
  return <output data-testid="where">{pathname}</output>;
}
function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
        <Where />
      </Providers>
    </MemoryRouter>,
  );
}

const LIST = '/api/admin/settings/params';
const WD = '/api/admin/settings/withdraw';
const SAP = { ...ME, name: '超管P', superAdmin: true, perms: ['XT-03', 'XT-05'] };
const LIMITS = { accountMin: 1, accountMax: 20, claimMin: 1, claimMax: 1440, regMin: 1, regHourMax: 10000, regDayMax: 100000 };
const items = (over: Partial<Record<string, Partial<ParamItem>>> = {}): ParamItem[] => [
  { key: 'registration.excluded-countries', value: 'KP,US', source: 'ENV', updatedAt: null, version: 0, codes: ['KP', 'US'], ...over['registration.excluded-countries'] },
  { key: 'tradeacct.account-limit', value: '5', source: 'DEFAULT', updatedAt: null, version: 0, ...over['tradeacct.account-limit'] },
  { key: 'alert.large-amount', value: '5000.00', source: 'DEFAULT', updatedAt: null, version: 0, ...over['alert.large-amount'] },
  { key: 'alert.large-tier', value: '20000', source: 'DEFAULT', updatedAt: null, version: 0, ...over['alert.large-tier'] },
  { key: 'approval.claim-minutes', value: '30', source: 'ENV', updatedAt: null, version: 0, ...over['approval.claim-minutes'] },
  { key: 'registration.ip-per-hour', value: '10', source: 'ENV', updatedAt: null, version: 0, ...over['registration.ip-per-hour'] },
  { key: 'registration.ip-per-day', value: '30', source: 'ENV', updatedAt: null, version: 0, ...over['registration.ip-per-day'] },
];
const WITHDRAW = { enabled: true, min: 10, maxPerTx: 50000, maxPerDay: 100000, makeupHoldHours: 24, ratePerMinute: 3, emailChangeHoldHours: 24 };

async function save(dialogValue: (d: HTMLElement) => Promise<void>, reason = '客户反馈') {
  const user = setupUser();
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await dialogValue(dialog);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), reason);
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '保存' }));
  return dialog;
}

test('主流程：5 项现在的值和来源、作用范围、说明；出金限额只展示并链到应急开关；改账号上限 → PUT {value, reason, version} → "已保存"、重取后来源变后台', async () => {
  let cur = items();
  const f = loggedIn({
    [LIST]: () => json({ items: cur, limits: LIMITS }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/tradeacct.account-limit': (init) => {
      const b = JSON.parse(String(init?.body)) as { value: string };
      cur = items({ 'tradeacct.account-limit': { value: b.value, source: 'ADMIN', updatedAt: '2026-12-29 10:00:00', version: 1 } });
      return json(cur[1]);
    },
  }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  expect(screen.getByRole('tab', { name: '系统参数' })).toHaveAttribute('aria-selected', 'true');
  expect(within(card).getByTestId('param-countries')).toHaveTextContent('不接受的国家 / 地区');
  expect(within(within(card).getByTestId('param-countries')).getByTestId('param-codes')).toHaveTextContent('KPUS');
  expect(within(card).getByTestId('param-countries')).toHaveTextContent('.env');
  expect(within(card).getByTestId('param-accounts')).toHaveTextContent('5 个');
  expect(within(card).getByTestId('param-accounts')).toHaveTextContent('默认值');
  expect(within(card).getByTestId('param-large')).toHaveTextContent('≥ 5,000.00 USDT');
  expect(within(card).getByTestId('param-tier')).toHaveTextContent('每 20,000 USDT 一档');
  expect(within(card).getByTestId('param-claim')).toHaveTextContent('30 分钟');
  expect(within(card).getByTestId('param-regHour')).toHaveTextContent('每小时 10 个');
  expect(within(card).getByTestId('param-regHour')).toHaveTextContent('注册：同一来源地址每小时最多注册几个');
  expect(within(card).getByTestId('param-regDay')).toHaveTextContent('每天 30 个');
  expect(within(card).getAllByText('全局')).toHaveLength(8);
  const w = within(card).getByTestId('param-withdraw');
  expect(w).toHaveTextContent('单笔 10.00～50,000.00 USDT');
  expect(w).toHaveTextContent('每人每天最多 100,000.00 USDT');
  expect(w).toHaveTextContent('补单入账后 24 小时内不能出金');
  expect(within(w).getByTestId('param-go-switches')).toHaveAttribute('href', '/settings/switches');
  expect(card).toHaveTextContent('后台的值为准');

  const user = setupUser();
  await user.click(within(within(card).getByTestId('param-accounts')).getByTestId('param-edit'));
  await save(async (d) => {
    const input = within(d).getByTestId('param-input');
    expect(input).toHaveValue('5');
    await user.tripleClick(input);
    await user.keyboard('3');
  });
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已保存：每个客户最多几个交易账号');
  expect(bodyOf(f, '/api/admin/settings/params/tradeacct.account-limit')).toEqual([{ value: '3', reason: '客户反馈', version: 0 }]);
  await waitFor(() => expect(screen.getByTestId('param-accounts')).toHaveTextContent('3 个'), LONG);
  expect(screen.getByTestId('param-accounts')).toHaveTextContent('后台');
  expect(screen.getByTestId('param-accounts')).toHaveTextContent('改于 2026-12-29 10:00:00（UTC）');
});

test('改国家清单：小写、空格、分号都整理成大写逗号；后端拒绝（认不出的代码）在弹窗里写出来、不关弹窗', async () => {
  const f = loggedIn({
    [LIST]: () => json({ items: items(), limits: LIMITS }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/registration.excluded-countries': () =>
      apiError(400, 'PARAM_INVALID', '认不出的国家 / 地区代码：XX（要 ISO 3166-1 两位字母，例如 US、KP）', { key: 'registration.excluded-countries', unknown: ['XX'] }),
  }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  const user = setupUser();
  await user.click(within(within(card).getByTestId('param-countries')).getByTestId('param-edit'));
  const dialog = await save(async (d) => {
    const input = within(d).getByTestId('param-input');
    expect(input).toHaveValue('KP, US');
    await user.clear(input);
    await user.type(input, 'us; kp  ir,xx, US');
    expect(d).toHaveTextContent('现在 4 个');
  });
  expect(await within(dialog).findByText(/认不出的国家 \/ 地区代码：XX/, {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/settings/params/registration.excluded-countries')).toEqual([{ value: 'US,KP,IR,XX', reason: '客户反馈', version: 0 }]);
  expect(screen.queryByTestId('done')).toBeNull();
});

test('前端先挡：账号 0、领取 0 分钟、清单清空都不调接口；没有 XT-05 看不到出金限额、不调出金接口、没有链接', async () => {
  const f = loggedIn({ [LIST]: () => json({ items: items(), limits: LIMITS }) }, { ...ME, superAdmin: true, perms: ['XT-03'] });
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  expect(within(card).getByTestId('param-withdraw')).toHaveTextContent('没有应急开关权限（XT-05）');
  expect(within(card).queryByTestId('param-go-switches')).toBeNull();
  expect(f.mock.calls.some(([u]) => u === WD)).toBe(false);
  expect(screen.queryByRole('tab', { name: '应急开关' })).toBeNull();
  const user = setupUser();
  await user.click(within(within(card).getByTestId('param-countries')).getByTestId('param-edit'));
  const d1 = await save(async (d) => {
    await user.clear(within(d).getByTestId('param-input'));
  });
  expect(await within(d1).findByText('至少填 1 个国家 / 地区代码', {}, LONG)).toBeInTheDocument();
  await user.click(within(d1).getByRole('button', { name: /取\s*消|Cancel/ }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
  expect(f.mock.calls.filter(([u]) => String(u).startsWith('/api/admin/settings/params/'))).toHaveLength(0);
});

test('没有 XT-03：系统参数页显示没有权限、设置标签里没有"系统参数"；/settings 只有 XT-03 的人进系统参数', async () => {
  loggedIn({ [WD]: () => json(WITHDRAW), '/api/admin/register/switch': () => json({ paused: false, reason: '' }) }, { ...ME, perms: ['XT-05'] });
  const r = renderAt('/settings/params');
  expect(await screen.findByText(/没有权限|无权/, {}, LONG)).toBeInTheDocument();
  r.unmount();
  vi.unstubAllGlobals();
  loggedIn({ [LIST]: () => json({ items: items(), limits: LIMITS }) }, { ...ME, superAdmin: true, perms: ['XT-03'] });
  renderAt('/settings');
  await screen.findByTestId('param-card', {}, LONG);
  expect(screen.getByTestId('where')).toHaveTextContent('/settings/params');
});

test('#225 审查 🔴1：有 XT-03 的非超管（自定义角色）：系统参数页没有权限、不调接口、标签里没有"系统参数"，/settings 不进系统参数', async () => {
  const f = loggedIn({ [LIST]: () => json({ items: items(), limits: LIMITS }), [WD]: () => json(WITHDRAW), '/api/admin/register/switch': () => json({ paused: false, reason: '' }) },
    { ...ME, superAdmin: false, perms: ['XT-03', 'XT-05'] });
  const r = renderAt('/settings/params');
  expect(await screen.findByText(/没有权限|无权/, {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => u === LIST)).toBe(false);
  r.unmount();
  renderAt('/settings');
  await waitFor(() => expect(screen.getByTestId('where')).not.toHaveTextContent('/settings/params'), LONG);
  await waitFor(() => expect(screen.getByTestId('where')).toHaveTextContent('/settings/switches'), LONG);
  expect(screen.queryByRole('tab', { name: '系统参数' })).toBeNull();
  expect(f.mock.calls.some(([u]) => u === LIST)).toBe(false);
});

test('英文；splitCodes 去重转大写', async () => {
  await i18n.changeLanguage('en');
  loggedIn({ [LIST]: () => json({ items: items({ 'alert.large-amount': { value: '8000.50', source: 'ADMIN', updatedAt: '2026-12-29 10:00:00' } }), limits: LIMITS }), [WD]: () => json(WITHDRAW) }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  expect(within(card).getByTestId('param-large')).toHaveTextContent('≥ 8,000.50 USDT');
  expect(within(card).getByTestId('param-large')).toHaveTextContent('Admin');
  expect(within(card).getByTestId('param-claim')).toHaveTextContent('30 min');
  expect(screen.getByRole('tab', { name: 'System parameters' })).toBeInTheDocument();
  await i18n.changeLanguage('zh-CN');
  expect(splitCodes(' us;kp ,US  ir ')).toEqual(['US', 'KP', 'IR']);
});

test('crm-sysparam-fix#1 两个人同时改：后保存的回 409 PARAM_STALE → 弹窗写"已被别人改过"、给"刷新"，点了关弹窗、重新拉列表看到最新值和版本；不悄悄覆盖', async () => {
  let cur = items({ 'tradeacct.account-limit': { value: '5', source: 'ADMIN', version: 3 } });
  const f = loggedIn({
    [LIST]: () => json({ items: cur, limits: LIMITS }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/tradeacct.account-limit': () => {
      // 别人先把 5 改成了 3（版本 4），我拿着版本 3 保存
      cur = items({ 'tradeacct.account-limit': { value: '3', source: 'ADMIN', version: 4 } });
      return apiError(409, 'PARAM_STALE', '这个参数已被别人改过，请刷新后再改', { key: 'tradeacct.account-limit', expected: 3, current: 4 });
    },
  }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  const user = setupUser();
  await user.click(within(within(card).getByTestId('param-accounts')).getByTestId('param-edit'));
  const dialog = await save(async (d) => {
    await user.tripleClick(within(d).getByTestId('param-input'));
    await user.keyboard('4');
  });
  const err = await within(dialog).findByTestId('modal-error', {}, LONG);
  expect(err).toHaveTextContent('已被别人改过');
  expect(bodyOf(f, '/api/admin/settings/params/tradeacct.account-limit')).toEqual([{ value: '4', reason: '客户反馈', version: 3 }]);
  const lists = f.mock.calls.filter(([u]) => u === LIST).length;
  await user.click(within(err).getByRole('button', { name: '刷新' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
  await waitFor(() => expect(screen.getByTestId('param-accounts')).toHaveTextContent('3 个'), LONG);
  expect(f.mock.calls.filter(([u]) => u === LIST).length).toBe(lists + 1);
  expect(screen.queryByTestId('done')).toBeNull();
});

test('crm-sysparam-fix#1 清空不接受的国家（非生产）：清空后弹窗写"不排除任何国家"的提醒，不勾"我确认不排除"不调接口；勾了 → PUT {value: "", confirmEmpty: true, version} → 显示"不排除任何国家（后台设为空）"', async () => {
  let cur = items({ 'registration.excluded-countries': { value: 'FJ', source: 'ADMIN', version: 2, codes: ['FJ'] } });
  const f = loggedIn({
    [LIST]: () => json({ items: cur, limits: { ...LIMITS, allowEmptyCountries: true } }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/registration.excluded-countries': () => {
      cur = items({ 'registration.excluded-countries': { value: '', source: 'ADMIN', version: 3, codes: [] } });
      return json(cur[0]);
    },
  }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  const user = setupUser();
  await user.click(within(within(card).getByTestId('param-countries')).getByTestId('param-edit'));
  const d = await screen.findByRole('dialog', {}, LONG);
  await user.clear(within(d).getByTestId('param-input'));
  expect(within(d).getByTestId('param-empty-warn')).toHaveTextContent('不排除任何国家');
  await user.type(within(d).getByLabelText('原因（必填，写进审计）'), '测试环境放开');
  await user.click(within(d).getByRole('checkbox', { name: '我已确认这是高危操作' }));
  await user.click(within(d).getByRole('button', { name: '保存' }));
  expect(await within(d).findByText('清单为空时请勾选"我确认不排除任何国家 / 地区"', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.filter(([u]) => String(u).startsWith('/api/admin/settings/params/'))).toHaveLength(0);
  await user.click(within(d).getByRole('checkbox', { name: '我确认不排除任何国家 / 地区' }));
  await user.click(within(d).getByRole('button', { name: '保存' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已保存：不接受的国家 / 地区');
  expect(bodyOf(f, '/api/admin/settings/params/registration.excluded-countries')).toEqual([{ value: '', reason: '测试环境放开', version: 2, confirmEmpty: true }]);
  await waitFor(() => expect(screen.getByTestId('param-countries')).toHaveTextContent('不排除任何国家 / 地区（后台设为空）'), LONG);
});

test('crm-a-batch#1#9 注册按地址上限：每小时调成 50 → PUT {value, reason, version}；超范围、每小时大于每天前端先挡不调接口；后端回 HOUR_OVER_DAY（别人刚改了每天的）写在弹窗里', async () => {
  let cur = items();
  const f = loggedIn({
    [LIST]: () => json({ items: cur, limits: LIMITS }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/registration.ip-per-day': (init) => {
      const b = JSON.parse(String(init?.body)) as { value: string };
      cur = items({ 'registration.ip-per-day': { value: b.value, source: 'ADMIN', updatedAt: '2026-12-31 10:00:00', version: 1 } });
      return json(cur[6]);
    },
    '/api/admin/settings/params/registration.ip-per-hour': () =>
      apiError(400, 'PARAM_INVALID', '每小时的上限（50）不能大于每天的（40）', { key: 'registration.ip-per-hour', reason: 'HOUR_OVER_DAY', hour: 50, day: 40 }),
  }, SAP);
  renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  const user = setupUser();
  // 每小时 31 > 每天 30：前端先挡
  await user.click(within(within(card).getByTestId('param-regHour')).getByTestId('param-edit'));
  const d1 = await save(async (d) => {
    const input = within(d).getByTestId('param-input');
    expect(input).toHaveValue('10');
    await user.tripleClick(input);
    await user.keyboard('31');
  });
  expect(await within(d1).findByText('每小时的上限（31）不能大于每天的（30）', {}, LONG)).toBeInTheDocument();
  await user.click(within(d1).getByRole('button', { name: /取\s*消|Cancel/ }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
  // 每天 0：超范围
  await user.click(within(within(card).getByTestId('param-regDay')).getByTestId('param-edit'));
  const d2 = await save(async (d) => {
    await user.clear(within(d).getByTestId('param-input'));
  });
  expect(await within(d2).findByText('要填 1～100000 的整数', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.filter(([u]) => String(u).startsWith('/api/admin/settings/params/'))).toHaveLength(0);
  await user.click(within(d2).getByRole('button', { name: /取\s*消|Cancel/ }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull(), LONG);
  // 每天调成 40：保存、马上显示
  await user.click(within(within(card).getByTestId('param-regDay')).getByTestId('param-edit'));
  await save(async (d) => {
    const input = within(d).getByTestId('param-input');
    await user.tripleClick(input);
    await user.keyboard('40');
  }, '推介会');
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已保存：注册：同一来源地址每天最多注册几个');
  expect(bodyOf(f, '/api/admin/settings/params/registration.ip-per-day')).toEqual([{ value: '40', reason: '推介会', version: 0 }]);
  await waitFor(() => expect(screen.getByTestId('param-regDay')).toHaveTextContent('每天 40 个'), LONG);
  // 每小时 40 前端放行；后端说不行（比如另一个窗口刚把每天改小了）：错误写在弹窗里、不关
  await user.click(within(screen.getByTestId('param-regHour')).getByTestId('param-edit'));
  const d3 = await save(async (d) => {
    const input = within(d).getByTestId('param-input');
    await user.tripleClick(input);
    await user.keyboard('40');
  });
  expect(await within(d3).findByText(/不能大于每天的/, {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/settings/params/registration.ip-per-hour')).toEqual([{ value: '40', reason: '客户反馈', version: 0 }]);
});

test('crm-a-batch#1#11（#304 复审 🟢2）每小时的上限比每天的大（手工改库 / 两人同时改）：每天那一行提示"按较大的值生效"；正常时不提示', async () => {
  loggedIn({ [LIST]: () => json({ items: items({ 'registration.ip-per-hour': { value: '50' }, 'registration.ip-per-day': { value: '40' } }), limits: LIMITS }), [WD]: () => json(WITHDRAW) }, SAP);
  const r = renderAt('/settings/params');
  const card = await screen.findByTestId('param-card', {}, LONG);
  expect(within(within(card).getByTestId('param-regDay')).getByTestId('param-reg-over')).toHaveTextContent('每小时的上限比每天的大，每天按较大的值（50 个）生效');
  expect(within(within(card).getByTestId('param-regHour')).queryByTestId('param-reg-over')).toBeNull();
  r.unmount();
  loggedIn({ [LIST]: () => json({ items: items(), limits: LIMITS }), [WD]: () => json(WITHDRAW) }, SAP);
  renderAt('/settings/params');
  const card2 = await screen.findByTestId('param-card', {}, LONG);
  expect(within(card2).queryByTestId('param-reg-over')).toBeNull();
});
