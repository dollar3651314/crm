import { render, screen, waitFor, within } from '@testing-library/react';
import { LONG, setupUser } from '../testsupport/user';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import { bodyOf, json, loggedIn } from '../testsupport/api';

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

const page = (items: object[]) => ({ items, total: items.length, size: 20, next: null });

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
      '/api/admin/risk/restrictions?size=20&status=ACTIVE': () => json(page([row()])),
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
      '/api/admin/risk/restrictions?size=20&status=ACTIVE': () => json(page([row()])),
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
      '/api/admin/risk/restrictions?size=20&status=ACTIVE': () => json(page([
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
});
