import { render, screen, waitFor, within } from '@testing-library/react';
import { LONG, setupUser } from '../testsupport/user';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { json, loggedIn } from '../testsupport/api';
import { money } from './CommissionPage';

const ME = { staffId: 7, name: '运营 O1', superAdmin: false, testAdmin: false, perms: ['FY-05'] };

const row = (ib: number, layer: number, amount: string, over: object = {}) => ({
  deal: 5001, login: 880001, timeUtc: '2027-01-05T09:56:00', serverDay: '2027-01-05', ibId: ib, ibNo: `C00000${ib}`, ibName: `IB${ib}`, layer,
  group: 'real\\std', symbolGroup: 'Forex\\Major', symbol: '', lots: '1', rate: amount, amount, reason: null, status: 'PENDING', ...over,
});

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <Providers>
        <App />
      </Providers>
    </MemoryRouter>,
  );
}

describe('B5-2 佣金明细', () => {
  it('千分位、两位小数，不经浮点', () => {
    expect(money('1234567.5')).toBe('1,234,567.50');
    expect(money('0.00')).toBe('0.00');
    expect(money('-1000')).toBe('-1,000.00');
    expect(money(null)).toBe('—');
  });

  it('列出这笔成交链上每个 IB 的佣金，统计卡是当前筛选合计；按账号筛选带上 login', async () => {
    const user = setupUser();
    const items = [row(3, 3, '6.00'), row(2, 2, '3.00'), row(1, 1, '1.00', { reason: 'UNCONFIGURED' })];
    loggedIn({
      '/api/admin/commission/items?size=20': () => json({ items, total: 3, size: 20, next: null, stats: { items: 3, deals: 1, amount: '1234.50' } }),
      '/api/admin/commission/items?size=20&login=880001': () => json({ items: items.slice(0, 1), total: 1, size: 20, next: null,
        stats: { items: 1, deals: 1, amount: '6.00' } }),
    }, ME);
    renderAt('/commission');
    expect(await screen.findByText('C000003 · IB3', {}, LONG)).toBeInTheDocument();
    const table = screen.getByRole('table');
    expect(within(table).getAllByText('待结算')).toHaveLength(3);
    expect(within(table).getByText('未配返佣')).toBeInTheDocument();
    expect(within(screen.getByTestId('comm-stats')).getByText('1,234.50')).toBeInTheDocument();

    await user.type(screen.getAllByLabelText('交易账号')[0], '880001');
    await user.click(screen.getByRole('button', { name: '查询' }));
    await waitFor(() => expect(within(screen.getByTestId('comm-stats')).getByText('6.00')).toBeInTheDocument(), LONG);
  });

  it('没有 FY-05 看不到', async () => {
    loggedIn({}, { ...ME, perms: ['FY-01'] });
    renderAt('/commission');
    expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  }, 25_000);
});
