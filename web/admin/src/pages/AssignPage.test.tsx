import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, json, loggedIn } from '../testsupport/api';
import { LONG, setupUser } from '../testsupport/user';
import { clearListState } from '../listState';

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

const OP = { ...ME, name: '运营O1', perms: ['KH-01', 'XS-04', 'XS-07'], dataScope: 'ALL' };
const row = (id: number, over: object = {}) => ({
  id, customerNo: `KH-20261209-000${id}`, email: 'x***@example.test', name: `客户${id}`, countryCode: 'VN', status: 'REGISTERED', salesId: null, salesName: null,
  parentIbId: null, parentIbName: null, tags: [], createdAt: '2026-12-09T08:00', refSource: 'NATURAL', kycVerifiedAt: null, lastLoginAt: null, ...over,
});
const page = (items: object[], over: object = {}) => ({ items, total: items.length, size: 10, next: null, stats: { verified: 0 }, ...over });
const POOL = '/api/admin/customers?size=10&unassigned=true';
const SALES = '/api/admin/customers/sales-options';
const sales = () => json({ items: [{ id: 31, name: '张三', status: 'DISABLED' }, { id: 32, name: '李四', status: 'ACTIVE' }, { id: 33, name: '王五', status: 'ACTIVE' }] });

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

/** 点开着的那个下拉里的选项（页面上同时有几个下拉，关掉的也还在 DOM 里） */
async function pick(title: string) {
  let el: HTMLElement | null = null;
  await waitFor(() => {
    el = document.querySelector(`.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option[title="${title}"]`);
    expect(el).not.toBeNull();
  }, LONG);
  await setupUser().click(el as unknown as HTMLElement);
}

test('分配销售页：要 XS-04～07 任一个，没有的显示没有权限；菜单里有"分配销售"', async () => {
  loggedIn({}, { ...ME, perms: ['KH-01'] });
  const { unmount } = renderAt('/assign');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  unmount();
  loggedIn({ [POOL]: () => json(page([])), [SALES]: sales }, OP);
  renderAt('/assign');
  expect(await screen.findByRole('heading', { name: '分配销售', level: 1 }, LONG)).toBeInTheDocument();
  expect(within(screen.getByRole('navigation', { name: '主菜单' })).getByRole('link', { name: '分配销售' })).toBeInTheDocument();
  expect(await screen.findByTestId('empty-never', {}, LONG)).toHaveTextContent('现在没有要分配的客户');
});

test('AC-12-01 待分配池（只取没有销售的客户）：给 Lan 选在职的销售点"分配" → POST /assign 一位客户 → 提示已分配、池重取', async () => {
  let n = 0;
  const f = loggedIn({
    [POOL]: () => json(n++ === 0 ? page([row(1, { name: 'Lan' })]) : page([])),
    [SALES]: sales,
    '/api/admin/customers/assign': () => json({ changed: 1 }),
  }, OP);
  renderAt('/assign');
  const pool = await screen.findByTestId('pool-card', {}, LONG);
  await within(pool).findByText('Lan', {}, LONG);
  const user = setupUser();
  // 没选销售点分配：就近提示、不发
  await user.click(within(pool).getByTestId('assign-1'));
  expect(await within(pool).findByRole('alert', {}, LONG)).toHaveTextContent('请选一位销售');
  await user.click(within(pool).getByRole('combobox', { name: '给 Lan 选销售' }));
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['李四', '王五']);
  await pick('李四');
  await user.click(within(pool).getByTestId('assign-1'));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已把 Lan 分给 李四');
  // AC-12-60：带上页面上看到的改前销售（待分配 = null）
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [1], salesId: 32, reason: '', expectedSales: { 1: null } }]);
  expect(await within(pool).findByTestId('empty-never', {}, LONG)).toBeInTheDocument();
});

test('转移客户：选转出的销售（已禁用的也能选）→ 取他名下的客户（salesId）→ 勾选批量转给另一位', async () => {
  const f = loggedIn({
    [POOL]: () => json(page([])),
    [SALES]: sales,
    '/api/admin/customers?size=10&salesId=31': () => json(page([row(4, { salesId: 31, salesName: '张三' }), row(5, { salesId: 31, salesName: '张三' })])),
    '/api/admin/customers/assign': () => json({ changed: 2 }),
  }, OP);
  renderAt('/assign');
  const card = await screen.findByTestId('xfer-card', {}, LONG);
  const user = setupUser();
  await user.click(within(card).getByRole('combobox', { name: '转出的销售' }));
  await pick('张三（已禁用）');
  const table = await within(card).findByRole('table', {}, LONG);
  await within(table).findByText('客户5', {}, LONG);
  await user.click(within(table).getAllByRole('checkbox')[0]);
  await user.click(within(card).getByTestId('batch-assign'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(within(dialog).getByTestId('batch-confirm')).toHaveTextContent('确定对选中的 2 条执行"转给…"');
  await user.click(within(dialog).getByRole('combobox', { name: '分给' }));
  await pick('王五');
  await user.click(within(dialog).getByRole('button', { name: /确\s*认/ }));
  expect(await screen.findByTestId('batch-result', {}, LONG)).toHaveTextContent('成功 2 条');
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [4, 5], salesId: 33, reason: '', expectedSales: { 4: 31, 5: 31 } }]);
});

const PREVIEW = '/api/admin/customers/handover-preview?fromStaff=31';
const preview = (n: number) => () => json({ customers: n, ibs: null, openFollowUps: null, dstFreeze: false });

test('离职交接（XS-07，AC-12-54 部分）：选离职的人后核对清单显示名下客户数（取自 handover-preview），IB 数、未完成跟进写"还没有这项数据"；接手人不列离职的人本人；没写原因、没勾确认不发；确认后 POST /handover', async () => {
  const f = loggedIn({
    [POOL]: () => json(page([])),
    [SALES]: sales,
    [PREVIEW]: preview(12),
    '/api/admin/customers/handover': () => json({ customers: 12, fromStaff: 31, toStaff: 32 }),
  }, { ...OP, perms: ['KH-01', 'XS-07'] });
  renderAt('/assign');
  const card = await screen.findByTestId('handover-card', {}, LONG);
  expect(screen.queryByTestId('xfer-card')).toBeNull();
  const user = setupUser();
  await user.click(within(card).getByRole('combobox', { name: '离职的销售' }));
  await pick('张三（已禁用）');
  expect(await within(card).findByText('名下客户 12 位', {}, LONG)).toBeInTheDocument();
  expect(within(card).getByTestId('ho-ibs')).toHaveTextContent('作为对接销售的 IB：还没有这项数据');
  expect(within(card).getByTestId('ho-fus')).toHaveTextContent('没做完的跟进：还没有这项数据');
  await user.click(within(card).getByRole('combobox', { name: '接手人' }));
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['李四', '王五']);
  await pick('李四');
  await user.click(within(card).getByTestId('ho-submit'));
  expect(await within(card).findByTestId('ho-error', {}, LONG)).toHaveTextContent('原因必填');
  await user.type(within(card).getByLabelText('原因（必填，写进审计）'), '张三离职');
  await user.click(within(card).getByTestId('ho-submit'));
  expect(await within(card).findByTestId('ho-error', {}, LONG)).toHaveTextContent('请先勾选二次确认');
  expect(bodyOf(f, '/api/admin/customers/handover')).toEqual([]);
  await user.click(within(card).getByRole('checkbox'));
  await user.click(within(card).getByTestId('ho-submit'));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已交接：张三 名下 12 位客户交给 李四');
  expect(bodyOf(f, '/api/admin/customers/handover')).toEqual([{ fromStaff: 31, toStaff: 32, reason: '张三离职' }]);
});

test('离职交接：后端拒绝（接手人已离职）时提示原因、留在原地', async () => {
  loggedIn({
    [POOL]: () => json(page([])),
    [SALES]: sales,
    [PREVIEW]: preview(0),
    '/api/admin/customers/handover': () => apiError(400, 'STAFF_NOT_ACTIVE', '接手人不存在或已离职'),
  }, OP);
  renderAt('/assign');
  const card = await screen.findByTestId('handover-card', {}, LONG);
  const user = setupUser();
  await user.click(within(card).getByRole('combobox', { name: '离职的销售' }));
  await pick('张三（已禁用）');
  await user.click(within(card).getByRole('combobox', { name: '接手人' }));
  await pick('王五');
  await user.type(within(card).getByLabelText('原因（必填，写进审计）'), '离职');
  await user.click(within(card).getByRole('checkbox'));
  await user.click(within(card).getByTestId('ho-submit'));
  await waitFor(() => expect(within(card).getByTestId('ho-error')).toHaveTextContent('接手人不存在或已离职'), LONG);
  expect(screen.queryByTestId('done')).toBeNull();
});

test('AC-12-51、AC-12-52、AC-12-53、AC-12-54 夏令时切换那一小时（sales-options 回 dstFreeze）：上方提示"夏令时切换中，请 09:00 后再批"；池里"分配"、批量转移、离职交接的"确认交接"都置灰（交接核对清单照样能看），不发请求', async () => {
  const f = loggedIn({
    [POOL]: () => json(page([row(1, { name: 'Lan' })])),
    [SALES]: () => json({ items: [{ id: 31, name: '张三', status: 'ACTIVE' }, { id: 32, name: '李四', status: 'ACTIVE' }], dstFreeze: true }),
    '/api/admin/customers?size=10&salesId=31': () => json(page([row(4, { salesId: 31, salesName: '张三' })])),
    [PREVIEW]: () => json({ customers: 1, ibs: null, openFollowUps: null, dstFreeze: true }),
  }, OP);
  renderAt('/assign');
  expect(await screen.findByTestId('dst-freeze', {}, LONG)).toHaveTextContent('夏令时切换中，请 09:00 后再批');
  const pool = screen.getByTestId('pool-card');
  await within(pool).findByText('Lan', {}, LONG);
  expect(within(pool).getByTestId('assign-1')).toBeDisabled();
  const card = screen.getByTestId('xfer-card');
  const user = setupUser();
  await user.click(within(card).getByRole('combobox', { name: '转出的销售' }));
  await pick('张三');
  const table = await within(card).findByRole('table', {}, LONG);
  await within(table).findByText('客户4', {}, LONG);
  await user.click(within(table).getAllByRole('checkbox')[0]);
  expect(within(card).getByTestId('batch-assign')).toBeDisabled();
  expect(within(card).getByTestId('batch-assign')).toHaveAttribute('title', '夏令时切换中，请 09:00 后再批');
  const ho = screen.getByTestId('handover-card');
  await user.click(within(ho).getByRole('combobox', { name: '离职的销售' }));
  await pick('张三');
  expect(await within(ho).findByText('名下客户 1 位', {}, LONG)).toBeInTheDocument();
  expect(within(ho).getByTestId('ho-submit')).toBeDisabled();
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([]);
  expect(bodyOf(f, '/api/admin/customers/handover')).toEqual([]);
});

test('AC-12-60 分配时别人刚把这位客户分走：后端 409 SALES_CHANGED → 行里提示"客户销售已变，请刷新"，不提示已分配', async () => {
  loggedIn({
    [POOL]: () => json(page([row(1, { name: 'Lan' })])),
    [SALES]: sales,
    '/api/admin/customers/assign': () => apiError(409, 'SALES_CHANGED', '客户销售已变，请刷新', { customerId: 1 }),
  }, OP);
  renderAt('/assign');
  const pool = await screen.findByTestId('pool-card', {}, LONG);
  await within(pool).findByText('Lan', {}, LONG);
  const user = setupUser();
  await user.click(within(pool).getByRole('combobox', { name: '给 Lan 选销售' }));
  await pick('李四');
  await user.click(within(pool).getByTestId('assign-1'));
  expect(await within(pool).findByRole('alert', {}, LONG)).toHaveTextContent('客户销售已变，请刷新');
  expect(screen.queryByTestId('done')).toBeNull();
});
