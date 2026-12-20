import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { rowState } from './PlansPage';

const ME = { staffId: 7, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['FY-01', 'FY-02', 'FY-03'] };

const cell = (cap: string, rates: Record<string, string> = {}) => ({
  key: 'real\\std|Forex|', group: 'real\\std', symbolGroup: 'Forex', symbol: '', label: 'real\\std × Forex', cap, rates, filled: Object.keys(rates).length > 0, sum: null,
});
const A = { id: 11, name: 'A' };
const B = { id: 12, name: 'B' };
const C = { id: 13, name: 'C' };
const D = { id: 14, name: 'D' };
const chain = (members: { id: number; name: string }[], rates: string[], cap = '10.00') => ({
  bottomIbId: members[members.length - 1].id, versionNo: 1, effectiveFrom: '2026-12-09 10:00:00', members,
  cells: [cell(cap, Object.fromEntries(members.map((m, i) => [String(m.id), rates[i]])))], status: 'ACTIVE', pendingNo: null,
});

const plan = { id: 5, name: '标准 D', status: 'DRAFT', active: null, open: { id: 9, no: 1, status: 'DRAFT', approvalNo: null, effectiveFrom: null, cells: [cell('10.00')] }, chainCount: 0 };

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B5-1 返佣方案', () => {
  it('合计 / 上限的判断：都空 = 没填、只填一部分 = 要么都填要么都不填、超上限标红（R-09-13、AC-09-10）', () => {
    expect(rowState({}, [1, 2], '10.00')).toBe('EMPTY');
    expect(rowState({ 1: '3', 2: '' }, [1, 2], '10.00')).toBe('PARTIAL');
    expect(rowState({ 1: '6', 2: '5' }, [1, 2], '10.00')).toBe('OVER');
    expect(rowState({ 1: '6', 2: '4' }, [1, 2], '10.00')).toBe('OK');
    expect(rowState({ 1: '0', 2: '0' }, [1, 2], '10.00')).toBe('OK');
  });

  it('方案列表：名字点进方案页', async () => {
    loggedIn({
      '/api/admin/rebate/plans?size=20': () => json({ items: [plan], total: 1, size: 20, next: null, stats: { plans: 1 } }),
    }, ME);
    renderAt('/plans');
    expect(await screen.findByRole('link', { name: '标准 D' }, LONG)).toHaveAttribute('href', '/plans/5');
    expect(screen.getByText('共 1 个方案')).toBeInTheDocument();
  });

  it('AC-09-07 没人用的方案：使用这个方案的 IB 链显示空状态"还没有 IB 用这个方案，点应用到 IB"', async () => {
    loggedIn({
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: ['real\\std'], symbolGroups: ['Forex'], symbols: ['EURUSD'], tops: [A] }),
      '/api/admin/rebate/plans/5/chains?size=20': () => json({ items: [], total: 0, size: 20, next: null, stats: { chains: 0 } }),
    }, ME);
    renderAt('/plans/5/chains');
    expect(await screen.findByText('还没有 IB 用这个方案，点应用到 IB', {}, LONG)).toBeInTheDocument();
  });

  it('AC-09-56 主路径：草稿方案应用到顶级 A，编辑器 3 张表、上限预填 10.00；写原因提交，3 条链一起发给后端', async () => {
    const user = setupUser();
    const api = loggedIn({
      '/api/admin/rebate/plans/5/apply-preview?topIbId=11': () => json({
        plan: { id: 5, name: '标准 D', draft: true }, top: A, ibCount: 4, cells: [cell('10.00')],
        chains: [chain([A, B], ['3.00', '7.00']), chain([A, B, C], ['1.00', '3.00', '6.00']), chain([A, D], ['1.00', '7.00'])],
        blocked: null,
      }),
      '/api/admin/rebate/plans/5/apply': () => json({ approvalNo: 'APR-20261209-0001', versionId: 9 }),
      '/api/admin/rebate/plans/5': () => json(plan),
      '/api/admin/rebate/options': () => json({ groups: ['real\\std'], symbolGroups: ['Forex'], symbols: ['EURUSD'], tops: [A] }),
    }, ME);
    renderAt('/plans/5/apply/11');
    expect(await screen.findByText('把 标准 D 应用到 A 的 IB 链', {}, LONG)).toBeInTheDocument();
    expect(screen.getAllByTestId(/^apply-chain-/)).toHaveLength(3);
    expect(screen.getByText('草稿方案：和链路额度一起复核、一起生效')).toBeInTheDocument();
    const submit = screen.getByRole('button', { name: '提交复核' });
    expect(submit).toBeDisabled();
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '上线');
    expect(submit).toBeEnabled();
    await user.click(submit);
    await waitFor(() => expect(bodyOf(api, '/api/admin/rebate/plans/5/apply')).toHaveLength(1), LONG);
    const body = bodyOf(api, '/api/admin/rebate/plans/5/apply')[0];
    expect(body.topIbId).toBe(11);
    expect(body.reason).toBe('上线');
    expect(body.chains.map((c: { bottomIbId: number }) => c.bottomIbId)).toEqual([12, 13, 14]);
    expect(body.chains[1].rates).toEqual([
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 11, rate: '1.00' },
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 12, rate: '3.00' },
      { group: 'real\\std', symbolGroup: 'Forex', symbol: '', ib: 13, rate: '6.00' },
    ]);
  });

  it('AC-09-08 / AC-09-10 新上限 8.00 下以 B、以 C 为链底两张表这一行标红，提交按钮灰', async () => {
    const user = setupUser();
    loggedIn({
      '/api/admin/rebate/plans/5/apply-preview?topIbId=11': () => json({
        plan: { id: 5, name: '标准 B', draft: false }, top: A, ibCount: 4, cells: [cell('8.00')],
        chains: [chain([A, B], ['3.00', '7.00'], '8.00'), chain([A, B, C], ['1.00', '3.00', '6.00'], '8.00'), chain([A, D], ['1.00', '7.00'], '8.00')],
        blocked: null,
      }),
    }, ME);
    renderAt('/plans/5/apply/11');
    await screen.findByText('把 标准 B 应用到 A 的 IB 链', {}, LONG);
    expect(screen.getByText('还有 2 条链超上限或只填了一部分')).toBeInTheDocument();
    expect(within(screen.getByTestId('apply-chain-13')).getByText('超上限')).toBeInTheDocument();
    expect(within(screen.getByTestId('apply-chain-14')).queryByText('超上限')).toBeNull();
    await user.type(screen.getByLabelText('原因（必填，复核人能看到）'), '换方案');
    expect(screen.getByRole('button', { name: '提交复核' })).toBeDisabled();
  });
});
