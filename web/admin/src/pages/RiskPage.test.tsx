import { render, screen, waitFor, within } from '@testing-library/react';
import { LONG, setupUser } from '../testsupport/user';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { clearListState } from '../listState';

const ME = { staffId: 7, name: '风控 R1', superAdmin: false, testAdmin: false, perms: ['FK-01', 'FK-02'] };

const row = (over: object = {}) => ({
  id: 1,
  customerId: 9,
  customerNo: 'C000009',
  customerName: 'Budi',
  type: 'WITHDRAWAL',
  status: 'ACTIVE',
  reason: '核查资金来源',
  addedByName: '风控 R1',
  addedAt: '2026-12-19T02:00:00',
  releasedByName: null,
  releasedAt: null,
  releaseReason: null,
  ...over,
});

const page = (items: object[], stats: object = { from: '2026-11-10', to: '2026-12-09' }) => ({ items, total: items.length, size: 20, next: null, stats });
// 整个文件 25 秒超时（同 CommissionPage.test：负载高时默认 5 秒会误红）
vi.setConfig({ testTimeout: 25_000 });
// 第 6 批 B6-9g LB-2（AC-35-06 L14）：列表默认近 30 天、前端显式发 span；时间段记 sessionStorage，每条用例从默认开始
const A30 = '/api/admin/risk/restrictions?size=20&span=30d&status=ACTIVE';
beforeEach(() => clearListState());

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B4-2 风控客户限制', () => {
  it('列出生效中的限制；加限制要客户号、原因和二次确认', async () => {
    const user = setupUser();
    const api = loggedIn({
      [A30]: () => json(page([row()])),
      '/api/admin/risk/restrictions': () => json(row({ id: 2, customerNo: 'C000010' })),
    }, ME);
    renderAt('/risk');
    expect(await screen.findByText('C000009 · Budi', {}, LONG)).toBeInTheDocument();
    expect(within(screen.getByRole('table')).getByText('生效中')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '加限制' }));
    const dialog = await screen.findByRole('dialog', {}, LONG);
    await user.type(within(dialog).getByLabelText('客户号'), 'C000010');
    await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '核查资金来源');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: '加限制' }));

    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/restrictions')).toHaveLength(1), LONG);
    expect(bodyOf(api, '/api/admin/risk/restrictions')[0]).toMatchObject({
      customerNo: 'C000010', type: 'WITHDRAWAL', reason: '核查资金来源', confirm: true,
    });
  });

  it('解除限制要原因和二次确认，提交 release 接口', async () => {
    const user = setupUser();
    const api = loggedIn({
      [A30]: () => json(page([row()])),
      '/api/admin/risk/restrictions/1/release': () => json(row({ status: 'RELEASED', releasedByName: '风控 R1' })),
    }, ME);
    renderAt('/risk');
    await screen.findByText('C000009 · Budi', {}, LONG);
    await user.click(screen.getByRole('button', { name: '解除' }));
    const dialog = await screen.findByRole('dialog', {}, LONG);
    await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '核查完毕');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: '解除' }));

    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/restrictions/1/release')).toHaveLength(1), LONG);
    expect(bodyOf(api, '/api/admin/risk/restrictions/1/release')[0]).toEqual({ reason: '核查完毕', confirm: true });
  });
  it('B5-8：只有 FY-06 的财务能冻结佣金，类型只有冻结佣金；限制出金那行没有解除按钮', async () => {
    const user = setupUser();
    const fin = { ...ME, name: '财务 F1', perms: ['FY-06'] };
    const api = loggedIn({
      [A30]: () => json(page([
        row({ id: 3, type: 'COMMISSION_FREEZE', customerNo: 'C000011', customerName: 'Ani' }),
        row(),
      ])),
      '/api/admin/risk/commission-freezes': () => json(row({ id: 4, type: 'COMMISSION_FREEZE' })),
      '/api/admin/risk/commission-freezes/3/release': () => json(row({ id: 3, type: 'COMMISSION_FREEZE', status: 'RELEASED' })),
    }, fin);
    renderAt('/risk');
    expect(await screen.findByText('C000011 · Ani', {}, LONG)).toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: '解除' })).toHaveLength(1);

    await user.click(screen.getByRole('button', { name: '加限制' }));
    const dialog = await screen.findByRole('dialog', {}, LONG);
    expect(within(dialog).getByText('冻结佣金')).toBeInTheDocument();
    await user.type(within(dialog).getByLabelText('客户号'), 'C000011');
    await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '疑似套佣');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: '加限制' }));

    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/commission-freezes')).toHaveLength(1), LONG);
    expect(bodyOf(api, '/api/admin/risk/commission-freezes')[0]).toEqual({ customerNo: 'C000011', reason: '疑似套佣', confirm: true });

    // 解除冻结佣金走自己的路径
    await user.click(screen.getByRole('button', { name: '解除' }));
    const rel = await screen.findByRole('dialog', {}, LONG);
    await user.type(within(rel).getByLabelText('原因（必填，写进审计）'), '核查完毕');
    await user.click(within(rel).getByRole('checkbox'));
    await user.click(within(rel).getByRole('button', { name: '解除' }));
    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/commission-freezes/3/release')).toHaveLength(1), LONG);
  });
  it('crm-regression-fix-a#1 N1.8：有 FK-01 能加"禁开新账号"（提示写清不影响出金）；禁开那行解除走 /restrictions/{id}/release、提示不发站内信', async () => {
    const user = setupUser();
    const api = loggedIn({
      [A30]: () => json(page([row({ id: 5, type: 'OPEN_ACCOUNT_BAN', customerNo: 'C000012', customerName: 'Rina' })])),
      '/api/admin/risk/restrictions': () => json(row({ id: 6, type: 'OPEN_ACCOUNT_BAN' })),
      '/api/admin/risk/restrictions/5/release': () => json(row({ id: 5, type: 'OPEN_ACCOUNT_BAN', status: 'RELEASED' })),
    }, ME);
    renderAt('/risk');
    expect(await screen.findByText('C000012 · Rina', {}, LONG)).toBeInTheDocument();
    expect(within(screen.getByRole('table')).getByText('禁开新账号')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: '加限制' }));
    const dialog = await screen.findByRole('dialog', {}, LONG);
    await user.click(within(dialog).getByRole('combobox', { name: '限制类型' }));
    await user.click(await screen.findByTitle('禁开新账号', {}, LONG));
    expect(dialog).toHaveTextContent('不能再开新的交易账号');
    expect(dialog).toHaveTextContent('出金、划转、提佣都不受影响');
    await user.type(within(dialog).getByLabelText('客户号'), 'C000012');
    await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '可疑多开');
    await user.click(within(dialog).getByRole('checkbox'));
    await user.click(within(dialog).getByRole('button', { name: '加限制' }));
    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/restrictions')).toHaveLength(1), LONG);
    expect(bodyOf(api, '/api/admin/risk/restrictions')[0]).toEqual({ customerNo: 'C000012', type: 'OPEN_ACCOUNT_BAN', reason: '可疑多开', confirm: true });

    await user.click(screen.getByRole('button', { name: '解除' }));
    const rel = await screen.findByRole('dialog', {}, LONG);
    expect(rel).toHaveTextContent('可以再开交易账号');
    await user.type(within(rel).getByLabelText('原因（必填，写进审计）'), '核查完毕');
    await user.click(within(rel).getByRole('checkbox'));
    await user.click(within(rel).getByRole('button', { name: '解除' }));
    await waitFor(() => expect(bodyOf(api, '/api/admin/risk/restrictions/5/release')).toHaveLength(1), LONG);
  });
});

describe('B6-9g L14 风控限制时间段', () => {
  const A7 = '/api/admin/risk/restrictions?size=20&span=7d&status=ACTIVE';
  const ALL = '/api/admin/risk/restrictions?size=20&span=all&status=ACTIVE';
  const lists = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/risk/restrictions?'));
  const pick = async (user: ReturnType<typeof setupUser>, title: string) => {
    await user.click(screen.getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle(title, {}, LONG));
  };

  it('首次请求就带 span=30d、下拉显示"近 30 天"、写后端回的起止；近 7 天没有 → "没有符合筛选条件的结果"，清除筛选回到 span=30d', async () => {
    const user = setupUser();
    const f = loggedIn({ [A30]: () => json(page([row()])), [A7]: () => json(page([], { from: '2026-12-03', to: '2026-12-09' })) }, ME);
    renderAt('/risk');
    expect(await screen.findByText(/C000009/, {}, LONG)).toBeInTheDocument();
    expect(lists(f)[0]).toBe(A30);
    expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
    expect(screen.getByTestId('range-hint')).toHaveTextContent('2026-11-10 至 2026-12-09');
    await pick(user, '近 7 天');
    expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
    expect(lists(f)).toContain(A7);
    await user.click(screen.getByTestId('clear-filters'));
    await waitFor(() => expect(lists(f).slice(-1)[0]).toBe(A30), LONG);
  });

  it('默认时间段下没有 → 说明只显示所选时间段（没有清除筛选）', async () => {
    loggedIn({ [A30]: () => json(page([])) }, ME);
    renderAt('/risk');
    expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
    expect(screen.queryByTestId('clear-filters')).toBeNull();
  });

  it('选"自定义"没填日期仍发 span=30d；自定义超 12 个月不发请求、写提示、不留旧行；换近 7 天出错不留旧行和范围提示', async () => {
    const user = setupUser();
    let fail = false;
    const f = loggedIn({ [A30]: () => json(page([row()])), [A7]: () => (fail ? apiError(500, 'BOOM') : json(page([]))) }, ME);
    renderAt('/risk');
    expect(await screen.findByText(/C000009/, {}, LONG)).toBeInTheDocument();
    await pick(user, '自定义');
    const start = await screen.findByPlaceholderText('开始日期', {}, LONG);
    for (const u of lists(f)) expect(u, '每个列表请求都带时间参数').toMatch(/[?&](span|from|to)=/);
    const before = lists(f).length;
    await user.click(start);
    await user.type(start, '2025-01-01');
    const end = screen.getByPlaceholderText('结束日期');
    await user.click(end);
    await user.type(end, '2026-12-09{enter}');
    expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
    expect(lists(f).length).toBe(before);
    expect(screen.queryByText(/C000009/)).toBeNull();
    await pick(user, '近 30 天');
    expect(await screen.findByText(/C000009/, {}, LONG)).toBeInTheDocument();
    fail = true;
    await pick(user, '近 7 天');
    await waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
    expect(screen.queryByText(/C000009/)).toBeNull();
    expect(screen.queryByTestId('range-hint')).toBeNull();
  });

  it('生效中的限制早于所选时间段：上方"另有 2 条"，点"看全部"发 span=all、提示消失（同 MT5 待处理提醒）', async () => {
    const user = setupUser();
    const f = loggedIn({
      [A30]: () => json(page([row()], { from: '2026-11-10', to: '2026-12-09', olderActive: 2 })),
      [ALL]: () => json(page([row(), row({ id: 3, customerNo: 'C000003' })], { from: null, to: '2026-12-09', olderActive: 0 })),
    }, ME);
    renderAt('/risk');
    expect(await screen.findByTestId('older-active', {}, LONG)).toHaveTextContent('另有 2 条生效中的限制早于所选时间段');
    await user.click(screen.getByTestId('older-active-all'));
    expect(await screen.findByText(/C000003/, {}, LONG)).toBeInTheDocument();
    expect(lists(f)).toContain(ALL);
    expect(screen.queryByTestId('older-active')).toBeNull();
  });
});

describe('crm-proto-gap-2 H13 风控统计卡', () => {
  it('生效中 / 限制出金 / 冻结佣金照后端按当前筛选算的全部（不是本页行数）；切到已解除后跟着变；后端没给统计数不显示卡片', async () => {
    const user = setupUser();
    const R = '/api/admin/risk/restrictions?size=20&span=30d&status=RELEASED';
    loggedIn({
      [A30]: () => json(page([row()], { from: '2026-11-10', to: '2026-12-09', active: 12, withdrawal: 9, commissionFreeze: 3, openAccountBan: 0 })),
      [R]: () => json(page([row({ id: 3, status: 'RELEASED' })], { from: '2026-11-10', to: '2026-12-09', active: 0, withdrawal: 0, commissionFreeze: 0, openAccountBan: 0 })),
    }, ME);
    renderAt('/risk');
    expect(await screen.findByTestId('kpi-risk-active', {}, LONG)).toHaveTextContent('生效中12');
    expect(screen.getByTestId('kpi-risk-withdrawal')).toHaveTextContent('限制出金9');
    expect(screen.getByTestId('kpi-risk-freeze')).toHaveTextContent('冻结佣金3');
    // 禁开新账号还没有入口（crm-regression-fix-a 做），卡片先不出
    expect(screen.queryByTestId('kpi-risk-ban')).toBeNull();
    await user.click(screen.getByRole('combobox', { name: '状态' }));
    await user.click(await screen.findByTitle('已解除', {}, LONG));
    await waitFor(() => expect(screen.getByTestId('kpi-risk-active')).toHaveTextContent('生效中0'), LONG);
    expect(screen.getByTestId('kpi-risk-withdrawal')).toHaveTextContent('限制出金0');
  });

  it('后端只给时间范围（没有统计数）：不显示统计卡', async () => {
    loggedIn({ [A30]: () => json(page([row()])) }, ME);
    renderAt('/risk');
    expect(await screen.findByText('C000009 · Budi', {}, LONG)).toBeInTheDocument();
    expect(screen.queryByTestId('kpi-risk-active')).toBeNull();
  });
});
