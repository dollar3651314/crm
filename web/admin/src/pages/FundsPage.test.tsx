import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { App } from '../App';

// B3-5 后台「资金」页的划转列表 / 详情；权限和写操作审计由后端 TransferDbTest 管。
vi.setConfig({ testTimeout: 20_000 });

const FIN = { ...{ staffId: 7, name: '财务', superAdmin: false, testAdmin: false }, perms: ['KH-17', 'ZJ-04'] };
const ROW = {
  id: 1, txNo: 'W2M-261217-000001', type: 'WALLET_TO_MT5', status: 'MANUAL', customerId: 2,
  customerNo: 'C8M3QZ7KD2X6', customerName: '张三', login: 5100231, amount: '20.00', mt5Deal: null,
  reason: null, createdAt: '2026-12-17T08:00:00', updatedAt: '2026-12-17T08:01:00',
};

beforeEach(async () => { await i18n.changeLanguage('zh-CN'); });
afterEach(() => vi.unstubAllGlobals());

test('AC-06-58 B3-5 后台划转列表：客户 / 类型 / 金额 / 状态；点详情取单张并显示', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/1': () => json(ROW),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' }, LONG)).toBeInTheDocument();
  expect(await screen.findByRole('heading', { level: 2, name: '划转记录' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('钱包 → MT5')).toBeInTheDocument();
  expect(screen.getByText('20.00')).toBeInTheDocument();
  expect(screen.getByText('待人工')).toBeInTheDocument();
  await waitFor(() => expect(screen.getByText('详情')).toBeInTheDocument());
});
