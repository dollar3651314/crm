import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, FULL, apiError, json, loggedIn } from '../testsupport/api';
import { setupUser } from '../testsupport/user';
import type { SimMailboxView } from './SimMailboxPage';

// 模拟邮箱（仅测试环境，crm-sim-mailbox#1）：菜单只在 me.simMailbox 为真时出现；页面看信、按邮箱查、验证码 / 链接单独列出；
// mt5-sim 不在时提示不可用；没权限（生产 / 非超管）直接输网址进来是"页面不存在"；页面上没有删信、发信。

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

const SA = { ...ME, name: '超管S', superAdmin: true, perms: ['XT-01', 'XT-08'], simMailbox: true };
const INVITE = 'http://127.0.0.1:8081/admin/invite#t=AbC-123';
const now = new Date().toISOString();

const VIEW: SimMailboxView = {
  available: true,
  limit: 20,
  mails: [
    { id: 3, to: ['staff@example.test'], subject: '邀请你加入 crm 后台', receivedAt: now, text: `点链接设置密码：${INVITE} 。`, codes: [], links: [INVITE] },
    { id: 2, to: ['a@example.test'], subject: '验证码', receivedAt: '2026-12-09T07:58:00Z', text: '单号 APR-261229；验证码 482913', codes: ['482913'], links: [] },
  ],
};

const mailUrl = (to = '') => `/api/admin/sim-mailbox?${new URLSearchParams({ to })}`;

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});

test('超管（me.simMailbox）：菜单里有"模拟邮箱（仅测试环境）"，点进去看到最近的信、验证码和邀请链接；按邮箱查发 to', async () => {
  const f = loggedIn({ [mailUrl()]: () => json(VIEW), [mailUrl('a@example.test')]: () => json({ ...VIEW, mails: [VIEW.mails[1]] }) }, SA);
  renderAt('/home');
  const user = setupUser();
  await user.click(await screen.findByTestId('menu-sim-mailbox'));
  const cards = await screen.findAllByTestId('sim-mail');
  expect(cards).toHaveLength(2);
  expect(within(cards[0]).getByText('邀请你加入 crm 后台')).toBeInTheDocument();
  const link = within(within(cards[0]).getByTestId('sim-mail-links')).getByRole('link', { name: INVITE });
  expect(link).toHaveAttribute('href', INVITE);
  expect(link).toHaveAttribute('rel', 'noopener noreferrer');
  expect(within(cards[0]).getByText(/0 分钟前/)).toBeInTheDocument();
  expect(within(within(cards[1]).getByTestId('sim-mail-codes')).getByText('482913')).toBeInTheDocument();
  expect(within(cards[1]).getByTestId('sim-mail-text')).toHaveTextContent('APR-261229');
  // 只读：没有删除、发送按钮
  expect(screen.queryByRole('button', { name: /删除|清空|发送/ })).toBeNull();

  await user.type(screen.getByTestId('sim-mail-to'), ' a@example.test ');
  await user.click(screen.getByTestId('sim-mail-search'));
  await waitFor(() => expect(screen.getAllByTestId('sim-mail')).toHaveLength(1));
  expect(f.mock.calls.map(([u]) => u)).toContain(mailUrl('a@example.test'));
});

test('mt5-sim 不在：提示"模拟邮箱不可用"，不是报错页', async () => {
  loggedIn({ [mailUrl()]: () => json({ available: false, limit: 20, mails: [] }) }, SA);
  renderAt('/sim-mailbox');
  expect(await screen.findByTestId('sim-mail-unavailable')).toHaveTextContent('模拟邮箱不可用');
});

test('没有信：显示"没有信"；后端 403 / 400：显示后端的提示', async () => {
  loggedIn({ [mailUrl()]: () => json({ available: true, limit: 20, mails: [] }), [mailUrl('x')]: () => apiError(400, 'BAD_EMAIL', '邮箱格式不对') }, SA);
  renderAt('/sim-mailbox');
  expect(await screen.findByTestId('sim-mail-empty')).toBeInTheDocument();
  const user = setupUser();
  await user.type(screen.getByTestId('sim-mail-to'), 'x');
  await user.click(screen.getByTestId('sim-mail-search'));
  expect(await screen.findByTestId('sim-mail-error')).toHaveTextContent('邮箱格式不对');
});

test('生产 / 非超管（me 没有 simMailbox）：菜单里没有这一项；直接输网址是"页面不存在"，一次都不请求模拟邮箱接口', async () => {
  for (const me of [FULL, { ...SA, simMailbox: false }]) {
    const f = loggedIn({}, me);
    const { unmount } = renderAt('/sim-mailbox');
    expect(await screen.findByText('没有这个页面')).toBeInTheDocument();
    expect(screen.queryByTestId('menu-sim-mailbox')).toBeNull();
    expect(f.mock.calls.filter(([u]) => String(u).startsWith('/api/admin/sim-mailbox'))).toHaveLength(0);
    unmount();
  }
});

test('crm-simmail-click#1：进页面自动查的那次还没回来就输邮箱点"查看" → 不吞点击：取消上一次、按邮箱再查，页面只显示后一次的结果', async () => {
  let firstSignal: AbortSignal | undefined;
  // 第一次（to=空）一直不回，直到被取消
  const hang = (init?: RequestInit) =>
    new Promise<Response>((_, reject) => {
      firstSignal = init?.signal ?? undefined;
      init?.signal?.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
    });
  const f = loggedIn({ [mailUrl()]: hang, [mailUrl('a@example.test')]: () => json({ ...VIEW, mails: [VIEW.mails[1]] }) }, SA);
  renderAt('/sim-mailbox');
  const user = setupUser();
  await waitFor(() => expect(f.mock.calls.map(([u]) => u)).toContain(mailUrl()));
  const btn = screen.getByTestId('sim-mail-search');
  expect(btn).toHaveAttribute('aria-busy', 'true');
  await user.type(screen.getByTestId('sim-mail-to'), 'a@example.test');
  await user.click(btn);
  await waitFor(() => expect(screen.getAllByTestId('sim-mail')).toHaveLength(1));
  expect(f.mock.calls.map(([u]) => u)).toContain(mailUrl('a@example.test'));
  expect(firstSignal?.aborted).toBe(true);
  expect(screen.queryByTestId('sim-mail-error')).toBeNull();
  await waitFor(() => expect(screen.getByTestId('sim-mail-search')).toHaveAttribute('aria-busy', 'false'));
});

test('crm-simmail-click#2（#247 审查 🟡2）：第一次请求已经回了、还没更新页面时触发了第二次 → 晚到的第一次结果不覆盖，页面只显示第二次的', async () => {
  // 第一次（to=空）：响应头先到（fetch 已经 resolve），正文由 releaseFirst 放行——模拟"回来了但页面还没来得及更新"
  let releaseFirst: (v: unknown) => void = () => {};
  const firstBody = new Promise((r) => { releaseFirst = r; });
  const lateFirst = () => ({ ok: true, status: 200, headers: new Headers(), json: () => firstBody }) as unknown as Response;
  const f = loggedIn({ [mailUrl()]: lateFirst, [mailUrl('a@example.test')]: () => json({ ...VIEW, mails: [VIEW.mails[1]] }) }, SA);
  renderAt('/sim-mailbox');
  const user = setupUser();
  await waitFor(() => expect(f.mock.calls.map(([u]) => u)).toContain(mailUrl()));
  await user.type(screen.getByTestId('sim-mail-to'), 'a@example.test');
  await user.click(screen.getByTestId('sim-mail-search'));
  await waitFor(() => expect(screen.getAllByTestId('sim-mail')).toHaveLength(1));
  // 第二次已经显示了，这时第一次的正文才到：不许把页面换回两封信
  releaseFirst(VIEW);
  await firstBody;
  await new Promise((r) => setTimeout(r, 50));
  expect(screen.getAllByTestId('sim-mail')).toHaveLength(1);
  expect(within(screen.getByTestId('sim-mail')).getByText('482913')).toBeInTheDocument();
  expect(screen.getByTestId('sim-mail-search')).toHaveAttribute('aria-busy', 'false');
});
