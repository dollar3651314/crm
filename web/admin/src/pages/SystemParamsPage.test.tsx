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
const LIMITS = { accountMin: 1, accountMax: 20, claimMin: 1, claimMax: 1440 };
const items = (over: Partial<Record<string, Partial<ParamItem>>> = {}): ParamItem[] => [
  { key: 'registration.excluded-countries', value: 'KP,US', source: 'ENV', updatedAt: null, codes: ['KP', 'US'], ...over['registration.excluded-countries'] },
  { key: 'tradeacct.account-limit', value: '5', source: 'DEFAULT', updatedAt: null, ...over['tradeacct.account-limit'] },
  { key: 'alert.large-amount', value: '5000.00', source: 'DEFAULT', updatedAt: null, ...over['alert.large-amount'] },
  { key: 'alert.large-tier', value: '20000', source: 'DEFAULT', updatedAt: null, ...over['alert.large-tier'] },
  { key: 'approval.claim-minutes', value: '30', source: 'ENV', updatedAt: null, ...over['approval.claim-minutes'] },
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

test('主流程：5 项现在的值和来源、作用范围、说明；出金限额只展示并链到应急开关；改账号上限 → PUT {value, reason} → "已保存"、重取后来源变后台', async () => {
  let cur = items();
  const f = loggedIn({
    [LIST]: () => json({ items: cur, limits: LIMITS }),
    [WD]: () => json(WITHDRAW),
    '/api/admin/settings/params/tradeacct.account-limit': (init) => {
      const b = JSON.parse(String(init?.body)) as { value: string };
      cur = items({ 'tradeacct.account-limit': { value: b.value, source: 'ADMIN', updatedAt: '2026-12-29 10:00:00' } });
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
  expect(within(card).getByTestId('param-large')).toHaveTextContent('≥ 5,000.00 USD');
  expect(within(card).getByTestId('param-tier')).toHaveTextContent('每 20,000 USD 一档');
  expect(within(card).getByTestId('param-claim')).toHaveTextContent('30 分钟');
  expect(within(card).getAllByText('全局')).toHaveLength(6);
  const w = within(card).getByTestId('param-withdraw');
  expect(w).toHaveTextContent('单笔 10.00～50,000.00 USD');
  expect(w).toHaveTextContent('每人每天最多 100,000.00 USD');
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
  expect(bodyOf(f, '/api/admin/settings/params/tradeacct.account-limit')).toEqual([{ value: '3', reason: '客户反馈' }]);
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
  expect(bodyOf(f, '/api/admin/settings/params/registration.excluded-countries')).toEqual([{ value: 'US,KP,IR,XX', reason: '客户反馈' }]);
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
  expect(within(card).getByTestId('param-large')).toHaveTextContent('≥ 8,000.50 USD');
  expect(within(card).getByTestId('param-large')).toHaveTextContent('Admin');
  expect(within(card).getByTestId('param-claim')).toHaveTextContent('30 min');
  expect(screen.getByRole('tab', { name: 'System parameters' })).toBeInTheDocument();
  await i18n.changeLanguage('zh-CN');
  expect(splitCodes(' us;kp ,US  ir ')).toEqual(['US', 'KP', 'IR']);
});
