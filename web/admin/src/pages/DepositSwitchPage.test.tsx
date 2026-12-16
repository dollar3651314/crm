import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, json, loggedIn, type Handler } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import type { DepositSettingsView } from './DepositSwitchPage';

// 设置 › 应急开关 › 入金（B3-1 后台半，AC-04-03 后台：关闭必填原因、★ 审计、显示状态 / 原因 / 网络）。
// 后端开关状态机、审计写入、原因落库由 crm-app 的 DepositAddressDbTest 管；这里只验界面发什么请求、怎么显示。
vi.setConfig({ testTimeout: 20_000 });

const URL = '/api/admin/settings/deposit';
const SA = { ...ME, name: '超管S', superAdmin: true, testAdmin: false, perms: ['XT-05'] };

const initial = (): DepositSettingsView => ({ enabled: true, reason: null, chains: ['TRC20', 'ERC20', 'BSC'] });

function stub(me: object = SA, extra: Record<string, Handler> = {}) {
  let latest: DepositSettingsView = initial();
  const f = loggedIn(
    {
      [URL]: (init) => {
        if (init?.method === 'PUT') {
          const b = JSON.parse(String(init.body)) as { enabled: boolean; reason?: string };
          latest = { enabled: b.enabled, reason: b.enabled ? '' : b.reason ?? '', chains: latest.chains };
        }
        return json(latest);
      },
      ...extra,
    },
    me,
  );
  return f;
}

const puts = (f: ReturnType<typeof loggedIn>) =>
  f.mock.calls
    .filter(([u, i]) => u === URL && (i as RequestInit | undefined)?.method === 'PUT')
    .map(([, i]) => JSON.parse(String((i as RequestInit).body)));

function renderAt(path = '/settings/deposit') {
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
afterEach(() => {
  vi.unstubAllGlobals();
});

test('AC-04-03 后台：XT-05 看到开启状态、三个支持网络；点关闭先弹原因框，空原因不发 PUT 并提示必填', async () => {
  const f = stub();
  renderAt();
  const card = await screen.findByTestId('switch-card', {}, LONG);
  expect(screen.getByTestId('switch-status')).toHaveTextContent('入金开启');
  for (const c of ['TRC20', 'ERC20', 'BSC']) expect(within(card).getByTestId(`switch-chain-${c}`)).toBeInTheDocument();
  const user = setupUser();
  await user.click(screen.getByTestId('switch-toggle'));
  const dlg = await screen.findByRole('dialog');
  await user.click(within(dlg).getByRole('button', { name: '确认关闭' }));
  expect(await screen.findByTestId('switch-reason-err')).toHaveTextContent('原因必填');
  await waitFor(() => expect(puts(f)).toHaveLength(0));
});

test('AC-04-03 后台：写原因关闭 → PUT enabled=false 带 reason，页面显示暂停原因；再开启 → PUT enabled=true、reason 为空串', async () => {
  const f = stub();
  renderAt();
  await screen.findByTestId('switch-card', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByTestId('switch-toggle'));
  const dlg = await screen.findByRole('dialog');
  await user.type(within(dlg).getByTestId('switch-reason-input'), 'TopUP 维护中，预计明天恢复');
  await user.click(within(dlg).getByRole('button', { name: '确认关闭' }));
  expect(await screen.findByTestId('switch-done')).toHaveTextContent('已关闭入金');
  expect(screen.getByTestId('switch-status')).toHaveTextContent('入金暂停');
  expect(await screen.findByTestId('switch-reason')).toHaveTextContent('TopUP 维护中，预计明天恢复');
  expect(puts(f)).toEqual([{ enabled: false, reason: 'TopUP 维护中，预计明天恢复' }]);
  await user.click(screen.getByTestId('switch-toggle'));
  await waitFor(() => expect(puts(f)).toHaveLength(2));
  expect(puts(f)[1]).toEqual({ enabled: true, reason: '' });
  expect(screen.getByTestId('switch-status')).toHaveTextContent('入金开启');
});

test('AC-04-03 后台：没有 XT-05 显示无权限，也不请求开关接口', async () => {
  const f = stub({ ...ME, perms: ['XT-01'] });
  renderAt();
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  await waitFor(() => {
    expect(f.mock.calls.some(([u]) => u === URL)).toBe(false);
  });
});
