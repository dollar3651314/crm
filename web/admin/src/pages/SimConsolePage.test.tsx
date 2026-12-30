import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, FULL, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { setupUser } from '../testsupport/user';
import type { SimResult } from './SimConsolePage';

// 模拟入金 / 交易（仅测试环境，crm-sim-console#1）：菜单只在 me.simConsole 为真时出现；进页面先看模拟器状态；模拟入金、模拟一笔交易发对参数、
// 显示后端给的结果原文和模拟器原文；参数不对显示后端的提示；请求没回来时按钮不能再点（不会连点入两笔金）；没权限直接输网址是"页面不存在"。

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

const SA = { ...ME, name: '超管S', superAdmin: true, perms: ['XT-01', 'XT-08'], simConsole: true };
const STATUS: SimResult = { ok: true, text: 'TopUP 模拟器：在跑\n到账 0 笔、打款 0 笔；最近的回调：', simStatus: 200, raw: '{"retcode":"0 Done"}' };
const DEP: SimResult = { ok: true, text: '✓ 已发到账回调，crm-app 收下了（100 USDT，TRC20）：刷新门户看钱包余额\n  事件号 evt_ABC', simStatus: 200, raw: '{"answer":{"eventId":"evt_ABC"}}' };
const TRADE: SimResult = { ok: false, text: '✗ 没有造（模拟器回 409）：保证金不够开 50 手', simStatus: 409, raw: '{"retcode":"10019 No money"}' };
const B = '/api/admin/sim-console';

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});

test('超管（me.simConsole）：菜单里有"模拟入金 / 交易（仅测试环境）"，进去先显示模拟器状态；模拟入金发客户号、金额、链，显示结果原文和模拟器原文', async () => {
  const f = loggedIn({ [B]: () => json(STATUS), [`${B}/deposit`]: () => json(DEP) }, SA);
  renderAt('/home');
  const user = setupUser();
  await user.click(await screen.findByTestId('menu-sim-console'));
  expect(await screen.findByTestId('sim-con-status-text')).toHaveTextContent('TopUP 模拟器：在跑');
  expect(screen.getByRole('heading', { level: 1, name: '模拟入金 / 交易（仅测试环境）' })).toBeInTheDocument();
  await user.type(screen.getByTestId('sim-con-deposit-no'), 'c8m3 qz7k d2x6');
  await user.type(screen.getByTestId('sim-con-deposit-amount'), '100');
  await user.click(screen.getByTestId('sim-con-deposit'));
  expect(await screen.findByTestId('sim-con-deposit-text')).toHaveTextContent('✓ 已发到账回调，crm-app 收下了（100 USDT，TRC20）');
  expect(screen.getByTestId('sim-con-deposit-raw')).toHaveTextContent('evt_ABC');
  expect(bodyOf(f, `${B}/deposit`)).toEqual([{ customerNo: 'c8m3 qz7k d2x6', amount: '100', chain: 'TRC20' }]);
});

test('模拟一笔交易：默认 0.1 手、+25、持仓 0.1、EURUSD；模拟器拒（保证金不够）显示"没有成功"和原话', async () => {
  const f = loggedIn({ [B]: () => json(STATUS), [`${B}/trade`]: () => json(TRADE) }, SA);
  renderAt('/sim-console');
  const user = setupUser();
  await screen.findByTestId('sim-con-status-text');
  await user.type(screen.getByTestId('sim-con-trade-target'), '8300001');
  await user.click(screen.getByTestId('sim-con-trade'));
  const res = await screen.findByTestId('sim-con-trade-result');
  expect(res).toHaveTextContent('没有成功');
  expect(res).toHaveTextContent('✗ 没有造（模拟器回 409）：保证金不够开 50 手');
  expect(bodyOf(f, `${B}/trade`)).toEqual([{ target: '8300001', symbol: 'EURUSD', lots: '0.10', profit: '25.00', holdLots: '0.10' }]);
});

test('参数不对（后端 400）：显示后端的提示原文；回调重放不填金额只发事件号，填了才带金额；暂停 / 恢复；改成交手数', async () => {
  const f = loggedIn({
    [B]: () => json(STATUS),
    [`${B}/deposit`]: () => apiError(400, 'BAD_PARAM', '金额要是大于 0 的数字（最多 6 位小数），例如 1000 或 250.5'),
    [`${B}/replay`]: () => json({ ok: true, text: '已把到账回调 evt_A 原样再发一次', simStatus: 200, raw: null }),
    [`${B}/pause`]: () => json({ ok: true, text: '✓ TopUP 模拟器已恢复服务', simStatus: 200, raw: null }),
    [`${B}/deal-lots`]: () => json({ ok: true, text: '✓ 已把模拟器里成交 102 的手数改成 0.2', simStatus: 200, raw: null }),
  }, SA);
  renderAt('/sim-console');
  const user = setupUser();
  await screen.findByTestId('sim-con-status-text');
  await user.type(screen.getByTestId('sim-con-deposit-amount'), 'abc');
  await user.click(screen.getByTestId('sim-con-deposit'));
  expect(await screen.findByTestId('sim-con-deposit-error')).toHaveTextContent('金额要是大于 0 的数字（最多 6 位小数），例如 1000 或 250.5');

  await user.type(screen.getByTestId('sim-con-replay-event'), 'evt_A');
  await user.click(screen.getByTestId('sim-con-replay'));
  await screen.findByTestId('sim-con-replay-text');
  await user.type(screen.getByTestId('sim-con-replay-amount'), '20');
  await user.click(screen.getByTestId('sim-con-replay'));
  await waitFor(() => expect(bodyOf(f, `${B}/replay`)).toHaveLength(2));
  expect(bodyOf(f, `${B}/replay`)).toEqual([{ eventId: 'evt_A' }, { eventId: 'evt_A', amount: '20' }]);

  await user.click(screen.getByTestId('sim-con-pause-on'));
  await waitFor(() => expect(bodyOf(f, `${B}/pause`)).toHaveLength(1));
  await waitFor(() => expect(screen.getByTestId('sim-con-pause-off')).toBeEnabled());
  await user.click(screen.getByTestId('sim-con-pause-off'));
  await waitFor(() => expect(bodyOf(f, `${B}/pause`)).toEqual([{ paused: true }, { paused: false }]));

  await user.type(screen.getByTestId('sim-con-deal-no'), '102');
  await user.type(screen.getByTestId('sim-con-deal-lots'), '0.2');
  await user.click(screen.getByTestId('sim-con-deal'));
  expect(await screen.findByTestId('sim-con-deal-text')).toHaveTextContent('✓ 已把模拟器里成交 102 的手数改成 0.2');
  expect(bodyOf(f, `${B}/deal-lots`)).toEqual([{ deal: '102', lots: '0.2' }]);
});

test('查看某笔成交（crm-sim-console#2）：按成交号 GET 只读查，显示结果一行和白名单原文；没填发 0 让后端按格式拒，显示后端的提示', async () => {
  const f = loggedIn({
    [B]: () => json(STATUS),
    [`${B}/deals/103`]: () => json({ ok: true, text: '成交 103：MT5 登录号 8300001，XAUUSD 卖，平仓 0.25 手，盈亏 -12.50', simStatus: 200, raw: '{"answer":{"Deal":103}}' }),
    [`${B}/deals/0`]: () => apiError(400, 'BAD_PARAM', '成交号只能是数字（模拟一笔交易的结果、后台"佣金与日结 › 佣金明细"里有）'),
  }, SA);
  renderAt('/sim-console');
  const user = setupUser();
  await screen.findByTestId('sim-con-status-text');
  await user.click(screen.getByTestId('sim-con-view'));
  expect(await screen.findByTestId('sim-con-view-error')).toHaveTextContent('成交号只能是数字');
  await user.type(screen.getByTestId('sim-con-view-no'), ' 103 ');
  await user.click(screen.getByTestId('sim-con-view'));
  expect(await screen.findByTestId('sim-con-view-text')).toHaveTextContent('成交 103：MT5 登录号 8300001，XAUUSD 卖，平仓 0.25 手，盈亏 -12.50');
  expect(screen.getByTestId('sim-con-view-raw')).toHaveTextContent('"Deal":103');
  const urls = f.mock.calls.map(([u, init]) => `${(init as RequestInit | undefined)?.method ?? 'GET'} ${String(u)}`).filter((u) => u.includes('/deals/'));
  expect(urls).toEqual([`GET ${B}/deals/0`, `GET ${B}/deals/103`]);
});

test('请求没回来时按钮不能再点：连点"模拟入金"只发一次（不会入两笔金）', async () => {
  let release: (r: Response) => void = () => {};
  const f = loggedIn({ [B]: () => json(STATUS), [`${B}/deposit`]: () => new Promise<Response>((r) => { release = r; }) }, SA);
  renderAt('/sim-console');
  const user = setupUser();
  await screen.findByTestId('sim-con-status-text');
  await user.type(screen.getByTestId('sim-con-deposit-no'), 'C8M3QZ7KD2X6');
  await user.type(screen.getByTestId('sim-con-deposit-amount'), '100');
  const btn = screen.getByTestId('sim-con-deposit');
  await user.click(btn);
  await waitFor(() => expect(btn).toBeDisabled());
  await user.click(btn).catch(() => {});
  expect(screen.getByTestId('sim-con-trade')).toBeDisabled();
  release(json(DEP));
  expect(await screen.findByTestId('sim-con-deposit-text')).toHaveTextContent('✓ 已发到账回调');
  expect(bodyOf(f, `${B}/deposit`)).toHaveLength(1);
  await waitFor(() => expect(btn).toBeEnabled());
});

test('生产 / 非超管（me 没有 simConsole）：菜单里没有这一项；直接输网址是"页面不存在"，一次都不请求测试环境接口', async () => {
  for (const me of [FULL, { ...SA, simConsole: false }]) {
    const f = loggedIn({}, me);
    const { unmount } = renderAt('/sim-console');
    expect(await screen.findByText('没有这个页面')).toBeInTheDocument();
    expect(screen.queryByTestId('menu-sim-console')).toBeNull();
    expect(f.mock.calls.filter(([u]) => String(u).startsWith(B))).toHaveLength(0);
    unmount();
  }
});
