import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, apiError, bodyOf, gateFirst, json, loggedIn, settle } from '../testsupport/api';
import { AddressCard, NoteCard } from './CustomerActions';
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

/** 运营：全部范围；看客户、打标签、改销售、看 / 改账号归属、改系统参数 */
const OP = { ...ME, name: '运营O1', perms: ['KH-01', 'KH-02', 'KH-11', 'KH-15', 'XS-04', 'XS-07', 'IB-01', 'IB-02', 'XT-03'], dataScope: 'ALL' };
/** 销售：只看名下，能写跟进 */
const SL = { ...ME, name: '销售张三', perms: ['KH-01', 'KH-15', 'XS-02'], dataScope: 'OWN' };

const row = (id: number, over: object = {}) => ({
  id,
  customerNo: `KH-20261209-${String(id).padStart(4, '0')}`,
  email: 'ri***@example.test',
  name: `客户${id}`,
  countryCode: 'MY',
  status: 'ACTIVE',
  salesId: 31,
  salesName: '张三',
  parentIbName: '林代理',
  parentIbNo: 'C8M3QZ7KD2X6',
  tags: [],
  createdAt: '2026-12-09T11:00',
  refSource: 'PROMO_LINK',
  kycVerifiedAt: '2026-12-09T12:00:00.123',
  lastLoginAt: null,
  lastFollowUp: null,
  lastFollowUpAt: null,
  ...over,
});
const page = (items: object[], over: object = {}) => ({ items, total: items.length, size: 10, next: null, stats: { verified: 1 }, ...over });
/** B6-9：客户列表默认按注册时间近 30 天，前端显式发 span=30d（后端不带时间参数就不筛） */
const LIST = '/api/admin/customers?size=10&span=30d';
const TAGS = '/api/admin/customers/tags?size=50';
const SALES = '/api/admin/customers/sales-options';
const tags = () => json(page([{ id: 1, name: '重点客户' }, { id: 2, name: 'VIP 意向' }]));
const sales = () => json({ items: [{ id: 31, name: '张三', status: 'ACTIVE' }, { id: 32, name: '李四', status: 'ACTIVE' }, { id: 33, name: '王五', status: 'DISABLED' }] });
const calls = (f: ReturnType<typeof loggedIn>) => f.mock.calls.map(([u]) => String(u));

const DETAIL = {
  ...row(7, { tags: undefined }),
  email: 'rina@example.test',
  promoCode: 'IB1A2B3C4D',
  kycLocked: false,
  tags: [{ id: 1, name: '重点客户' }],
  followUps: [{ id: 3, staffId: 31, staffName: '张三', content: '已电话，周五再联系', createdAt: '2026-12-10T09:00:00' }],
  accounts: [{ login: 5100231, group: 'real\\std', leverage: 100, status: 'ACTIVE' }],
  ibId: null,
};

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('AC-35-04 只看名下的销售打开客户列表：标题"名下客户"、上方写数据范围"名下"、客户总数是后端按范围算的总数；没有按销售筛的下拉，也不发 salesId', async () => {
  const f = loggedIn({ [LIST]: () => json(page([row(1)], { total: 3, stats: { verified: 2 } })), [TAGS]: tags }, SL);
  renderAt('/customers');
  expect(await screen.findByRole('heading', { name: '名下客户' }, LONG)).toBeInTheDocument();
  await screen.findByText('客户1', {}, LONG);
  expect(screen.getByTestId('scope-hint')).toHaveTextContent('数据范围：名下');
  expect(screen.getByTestId('kpi-total')).toHaveTextContent('客户总数3');
  expect(screen.getByTestId('kpi-verified')).toHaveTextContent('已认证2');
  expect(screen.queryByRole('combobox', { name: '销售' })).toBeNull();
  expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?'))).toEqual([LIST]);
  expect(calls(f)).not.toContain(SALES);
});

test('客户列表（全部范围）：每行客户、注册时间、认证、上级 IB（没有写"没有上级（不返佣）"）、销售（没有写"待分配"）、来源；点行进档案', async () => {
  loggedIn({
    [LIST]: () => json(page([row(1), row(2, { salesId: null, salesName: null, parentIbName: null, parentIbNo: null, kycVerifiedAt: null, refSource: 'NATURAL', status: 'REGISTERED' })])),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/customers/1': () => json({ ...DETAIL, id: 1, name: '客户1' }),
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: { login: 5100231, ibId: 5, ibName: '林代理' } }),
  }, OP);
  renderAt('/customers');
  expect(await screen.findByRole('heading', { name: '客户' }, LONG)).toBeInTheDocument();
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('客户2', {}, LONG);
  const r2 = within(table).getByText('客户2').closest('tr') as HTMLElement;
  expect(r2).toHaveTextContent('没有上级（不返佣）');
  expect(r2).toHaveTextContent('待分配');
  expect(r2).toHaveTextContent('未认证');
  expect(r2).toHaveTextContent('已注册');
  expect(r2).toHaveTextContent('自然流量');
  const r1 = within(table).getByText('客户1').closest('tr') as HTMLElement;
  expect(r1).toHaveTextContent('林代理');
  expect(r1).toHaveTextContent('张三');
  expect(r1).toHaveTextContent('2026-12-09 11:00');
  expect(screen.queryByTestId('scope-hint')).toBeNull();
  const user = setupUser();
  await user.click(within(r1).getByText('MY'));
  expect(await screen.findByTestId('cust-overview', {}, LONG)).toHaveTextContent('KH-20261209-0007');
});

test('客户列表翻页：第 2 页把后端给的游标原样带到 after；筛状态、标签、销售都按名字发', async () => {
  const c = '1765278000000_11';
  const f = loggedIn({
    [LIST]: () => json(page([row(12), row(11)], { total: 3, next: c })),
    [`${LIST}&after=${c}`]: () => json(page([row(10)], { total: 3 })),
    [`${LIST}&status=DISABLED`]: () => json(page([row(9, { status: 'DISABLED' })])),
    [`${LIST}&status=DISABLED&tagId=2`]: () => json(page([])),
    [`${LIST}&status=DISABLED&tagId=2&salesId=32`]: () => json(page([])),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  await screen.findByText('客户12', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByTestId('pager-next'));
  await screen.findByText('客户10', {}, LONG);
  expect(calls(f)).toContain(`${LIST}&after=${c}`);
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('已禁用', {}, LONG));
  await screen.findByText('客户9', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '标签' }));
  await user.click(await screen.findByTitle('VIP 意向', {}, LONG));
  await screen.findByTestId('empty-filtered', {}, LONG);
  await user.click(screen.getByRole('combobox', { name: '销售' }));
  await user.click(await screen.findByTitle('李四', {}, LONG));
  await waitFor(() => expect(calls(f)).toContain(`${LIST}&status=DISABLED&tagId=2&salesId=32`), LONG);
});

test('AC-35-07 批量打标签：勾 3 位（其中 1 位已禁用）→ 确认框先选标签、写"3 条" → 每位发一次打标签 → 结果"成功 3 条"', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2, { status: 'DISABLED' }), row(3)])),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/customers/1/tags': () => json({ ok: true }),
    '/api/admin/customers/2/tags': () => json({ ok: true }),
    '/api/admin/customers/3/tags': () => json({ ok: true }),
  }, OP);
  renderAt('/customers');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('客户3', {}, LONG);
  const user = setupUser();
  await user.click(within(table).getAllByRole('checkbox')[0]);
  expect(screen.getByTestId('batch-bar')).toHaveTextContent('已选 3 条');
  await user.click(screen.getByTestId('batch-tag'));
  expect(await screen.findByTestId('batch-confirm', {}, LONG)).toHaveTextContent('确定对选中的 3 条执行"批量打标签"');
  const dialog = screen.getByRole('dialog');
  // 没选标签先点确认：拦下、不发请求
  await user.click(within(dialog).getByRole('button', { name: /确\s*认/ }));
  expect(await within(dialog).findByTestId('batch-error', {}, LONG)).toHaveTextContent('请选一个标签');
  expect(calls(f).filter((u) => u.endsWith('/tags'))).toEqual([]);
  await user.click(within(dialog).getByRole('combobox', { name: '标签' }));
  await user.click(await screen.findByTitle('VIP 意向', {}, LONG));
  await user.click(within(dialog).getByRole('button', { name: /确\s*认/ }));
  const done = await screen.findByTestId('batch-result', {}, LONG);
  expect(done).toHaveTextContent('成功 3 条');
  for (const id of [1, 2, 3]) expect(bodyOf(f, `/api/admin/customers/${id}/tags`)).toEqual([{ tagIds: [2] }]);
});

test('批量分配销售：确认框选"分给"（只列在职的），一次 POST /assign 带全部客户 id', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2)])),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/customers/assign': () => json({ changed: 2 }),
  }, OP);
  renderAt('/customers');
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('客户2', {}, LONG);
  const user = setupUser();
  await user.click(within(table).getAllByRole('checkbox')[0]);
  await user.click(screen.getByTestId('batch-assign'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dialog).getByRole('combobox', { name: '分给' }));
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['张三', '李四']);
  await user.click(await screen.findByTitle('李四', {}, LONG));
  await user.click(within(dialog).getByRole('button', { name: /确\s*认/ }));
  expect(await screen.findByTestId('batch-result', {}, LONG)).toHaveTextContent('成功 2 条');
  // AC-12-60：带上每位客户页面上看到的销售
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [1, 2], salesId: 32, reason: '', expectedSales: { 1: 31, 2: 31 } }]);
});

test('AC-35-05 客户列表选每页 50、筛"已认证"（verified=true），去别的页再回来还在；退出登录（清掉记住的筛选）后恢复默认每页 10、不筛', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1)])),
    '/api/admin/customers?size=50&span=30d': () => json(page([row(1)])),
    '/api/admin/customers?size=50&span=30d&verified=true': () => json(page([row(5)])),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/home/todos': () => json({ items: [] }),
  }, OP);
  const first = renderAt('/customers');
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '每页条数' }));
  await user.click(await screen.findByTitle('50 条/页', {}, LONG));
  await waitFor(() => expect(calls(f)).toContain('/api/admin/customers?size=50&span=30d'), LONG);
  await user.click(screen.getByRole('combobox', { name: '认证' }));
  await user.click(await screen.findByTitle('已认证', {}, LONG));
  await screen.findByText('客户5', {}, LONG);
  first.unmount();
  f.mockClear();
  // 回来（同一次浏览器会话）：直接按记住的每页 50 + 已认证取
  const again = renderAt('/customers');
  await screen.findByText('客户5', {}, LONG);
  expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?'))).toEqual(['/api/admin/customers?size=50&span=30d&verified=true']);
  again.unmount();
  // 退出登录时清掉（AppLayout 退出调 clearListState）：重新进来是默认
  clearListState();
  f.mockClear();
  renderAt('/customers');
  await screen.findByText('客户1', {}, LONG);
  expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?'))).toEqual([LIST]);
});

test('AC-31-02 打开不在自己数据范围内的客户档案网址：后端 404 → 页面写"无权查看或客户不存在"、不显示任何资料，给"回客户列表"', async () => {
  loggedIn({ '/api/admin/customers/99': () => apiError(404, 'CUSTOMER_NOT_FOUND', '客户不存在') }, SL);
  renderAt('/customers/99');
  const r = await screen.findByTestId('cust-not-found', {}, LONG);
  expect(r).toHaveTextContent('无权查看或客户不存在');
  expect(screen.queryByTestId('cust-overview')).toBeNull();
  expect(within(r).getByRole('link', { name: '回客户列表' })).toHaveAttribute('href', '/customers');
});

test('客户档案：概况（默认上级、销售、认证、来源 + 推广码）、标签、交易账号的上级 IB、跟进记录；没有 KH-02 时提示邮箱已打码', async () => {
  loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, email: 'ri***@example.test' }),
    [TAGS]: tags,
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: { login: 5100231, ibId: 6, ibName: '周代理', ibNo: 'CZZZZ0000001', ibPromoCode: 'IB00000006' } }),
  }, { ...OP, perms: ['KH-01', 'KH-11', 'KH-15', 'IB-01'] });
  renderAt('/customers/7');
  const ov = await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('客户 / 客户7 · 客户档案');
  // PR #43 审查 🟡：上级 IB 显示客户号，不显示内部 id
  expect(within(ov).getByTestId('cust-parent')).toHaveTextContent('林代理 C8M3QZ7KD2X6');
  expect(within(ov).getByTestId('cust-parent')).not.toHaveTextContent('IB 5');
  expect(within(ov).getByTestId('cust-sales')).toHaveTextContent('张三');
  expect(ov).toHaveTextContent('推广链接 · IB1A2B3C4D');
  expect(ov).toHaveTextContent('已认证 2026-12-09 12:00:00');
  expect(within(ov).getByTestId('cust-email')).toHaveTextContent('ri***@example.test');
  expect(ov).toHaveTextContent('邮箱已打码');
  expect(within(screen.getByTestId('cust-tags')).getByText('重点客户')).toBeInTheDocument();
  expect(await screen.findByTestId('owner-5100231', {}, LONG)).toHaveTextContent('周代理 CZZZZ0000001');
  expect(screen.getByTestId('owner-5100231')).not.toHaveTextContent('IB 6');
  // 没有 KH-02：没有 KYC 资料块
  expect(screen.queryByTestId('cust-kyc')).toBeNull();
  expect(screen.getByTestId('fu-item')).toHaveTextContent('已电话，周五再联系');
  expect(screen.getByTestId('fu-item')).toHaveTextContent('张三 · 2026-12-10 09:00:00');
  // 没有 XS-02 / XS-04 / IB-02：没有写跟进、改销售、改账号上级
  expect(screen.queryByTestId('fu-add')).toBeNull();
  expect(screen.queryByTestId('change-sales')).toBeNull();
  expect(screen.queryByTestId('owner-move-5100231')).toBeNull();
});

test('客户档案：销售写跟进（空的拦下不发；保存发 trim 后的内容、刷新档案）', async () => {
  let n = 0;
  const f = loggedIn({
    '/api/admin/customers/7': () => json(n++ === 0 ? DETAIL : { ...DETAIL, followUps: [{ id: 4, staffId: 7, staffName: '销售张三', content: '第二次电话', createdAt: '2026-12-11T09:00:00' }, ...DETAIL.followUps] }),
    '/api/admin/customers/7/follow-ups': () => json({ ok: true }),
  }, SL);
  renderAt('/customers/7');
  const user = setupUser();
  await user.click(await screen.findByTestId('fu-add', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dialog).getByRole('button', { name: '保存跟进' }));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('请写跟进内容');
  await user.type(within(dialog).getByLabelText('跟进内容'), '  第二次电话  ');
  await user.click(within(dialog).getByRole('button', { name: '保存跟进' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('跟进已保存');
  expect(bodyOf(f, '/api/admin/customers/7/follow-ups')).toEqual([{ content: '第二次电话' }]);
  await waitFor(() => expect(screen.getAllByTestId('fu-item')).toHaveLength(2), LONG);
});

test('客户档案：改销售（原因 + 确认，只列在职的、不列现在的销售）；加标签、去标签；改账号上级提交审批', async () => {
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/customers/assign': () => json({ changed: 1 }),
    '/api/admin/customers/7/tags': () => json({ ok: true }),
    '/api/admin/customers/7/tags/1': () => json({ ok: true }),
    '/api/admin/ib/accounts/5100231/owner': (init) => json(init?.method === 'POST' ? { status: 'PENDING', login: 5100231 } : { owner: {} }),
  }, OP);
  renderAt('/customers/7');
  const user = setupUser();
  expect(await screen.findByTestId('owner-5100231', {}, LONG)).toHaveTextContent('没有上级（不返佣）');
  await user.click(screen.getByTestId('change-sales'));
  let dialog = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dialog).getByRole('combobox', { name: '分给' }));
  const shown = Array.from(document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')).map((o) => o.getAttribute('title'));
  expect(shown).toEqual(['李四']);
  await user.click(await screen.findByTitle('李四', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '客户要求换人');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '改销售' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已改给 李四');
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [7], salesId: 32, reason: '客户要求换人', expectedSales: { 7: 31 } }]);

  await user.click(screen.getByRole('combobox', { name: '标签' }));
  await user.click(await screen.findByTitle('VIP 意向', {}, LONG));
  await user.click(screen.getByTestId('tag-add'));
  await waitFor(() => expect(bodyOf(f, '/api/admin/customers/7/tags')).toEqual([{ tagIds: [2] }]), LONG);
  await user.click(screen.getByTestId('cust-tag').querySelector('.ant-tag-close-icon') as HTMLElement);
  await waitFor(() => expect(f.mock.calls.some(([u, i]) => u === '/api/admin/customers/7/tags/1' && (i as RequestInit).method === 'DELETE')).toBe(true), LONG);

  await user.click(screen.getByTestId('owner-move-5100231'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  // PR #43 审查 🟡：填 IB 的客户号或推广码，不填内部 id
  await user.type(within(dialog).getByLabelText('新上级 IB 的客户号或推广码'), ' C8M3 QZ7K D2X6 ');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '客户要求');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '提交审批' }));
  expect(await screen.findByText('已提交审批：交易账号 5100231 改上级，批准后生效', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/ib/accounts/5100231/owner')).toEqual([{ ib: 'C8M3 QZ7K D2X6', reason: '客户要求' }]);
});

test('客户档案（这位客户是 IB）：列出归属这位 IB 的账号、系统默认上级是不是它；XT-03 设为默认上级发客户号', async () => {
  let dp = { customerId: '', customerNo: '', name: '' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, ibId: 5, ibPromoCode: 'IB0000AAAA' }),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: {} }),
    '/api/admin/ib/accounts?ibId=5&size=50': () => json(page([{ login: 5100300, effectiveFrom: '2026-12-01T00:00' }])),
    '/api/admin/ib/default-parent?size=10': () => json(page([dp])),
    '/api/admin/ib/default-parent': () => {
      dp = { customerId: '7', customerNo: DETAIL.customerNo, name: '客户7' };
      return json({ ok: true });
    },
  }, OP);
  renderAt('/customers/7');
  const ib = await screen.findByTestId('cust-ib', {}, LONG);
  expect(within(ib).getByRole('heading', { level: 2 })).toHaveTextContent('这位客户是 IB（推广码 IB0000AAAA）');
  expect(await within(ib).findByTestId('ib-accounts', {}, LONG)).toHaveTextContent('5100300 自 2026-12-01 00:00 起');
  expect(await within(ib).findByTestId('dp-no', {}, LONG)).toHaveTextContent('没有设');
  const user = setupUser();
  await user.click(within(ib).getByTestId('dp-set'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '自然流量挂这里');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: /保\s*存/ }));
  expect(await within(ib).findByTestId('dp-yes', {}, LONG)).toHaveTextContent('就是这位 IB');
  expect(bodyOf(f, '/api/admin/ib/default-parent')).toEqual([{ customerNo: DETAIL.customerNo, reason: '自然流量挂这里' }]);
});

test('AC-35-05 客户列表按"已认证"筛：认证下拉选"已认证"发 verified=true，列表和总数换成后端回的；再选"未认证"发 verified=false', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2, { kycVerifiedAt: null })], { total: 2 })),
    [`${LIST}&verified=true`]: () => json(page([row(1)], { total: 1 })),
    [`${LIST}&verified=false`]: () => json(page([row(2, { kycVerifiedAt: null })], { total: 1 })),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  await screen.findByText('客户2', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '认证' }));
  await user.click(await screen.findByTitle('已认证', {}, LONG));
  await waitFor(() => expect(screen.queryByText('客户2')).toBeNull(), LONG);
  expect(calls(f)).toContain(`${LIST}&verified=true`);
  expect(screen.getByText('客户1')).toBeInTheDocument();
  await user.click(screen.getByRole('combobox', { name: '认证' }));
  await user.click(await screen.findByTitle('未认证', {}, LONG));
  await screen.findByText('客户2', {}, LONG);
  expect(calls(f)).toContain(`${LIST}&verified=false`);
});

test('AC-12-60 档案里改销售时别人刚改过：后端 409 SALES_CHANGED → 红框"客户销售已变，请刷新"+"刷新"按钮，点刷新关弹窗、重取档案', async () => {
  let n = 0;
  const f = loggedIn({
    '/api/admin/customers/7': () => {
      n++;
      return json(DETAIL);
    },
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: {} }),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: null }),
    '/api/admin/customers/assign': () => apiError(409, 'SALES_CHANGED', '客户销售已变，请刷新', { customerId: 7 }),
  }, OP);
  renderAt('/customers/7');
  const user = setupUser();
  await user.click(await screen.findByTestId('change-sales', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dialog).getByRole('combobox', { name: '分给' }));
  await user.click(await screen.findByTitle('李四', {}, LONG));
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '换人');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '改销售' }));
  const err = await within(dialog).findByTestId('modal-error', {}, LONG);
  expect(err).toHaveTextContent('客户销售已变，请刷新');
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [7], salesId: 32, reason: '换人', expectedSales: { 7: 31 } }]);
  const before = n;
  await user.click(within(err).getByRole('button', { name: '刷新' }));
  await waitFor(() => expect(n).toBe(before + 1), LONG);
  expect(screen.queryByTestId('done')).toBeNull();
});

test('AC-12-51 档案里夏令时切换那一小时（sales-options 回 dstFreeze）："改销售"置灰并写原因', async () => {
  loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    [TAGS]: tags,
    [SALES]: () => json({ items: [{ id: 32, name: '李四', status: 'ACTIVE' }], dstFreeze: true }),
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: {} }),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: null }),
  }, OP);
  renderAt('/customers/7');
  const ov = await screen.findByTestId('cust-overview', {}, LONG);
  expect(await within(ov).findByTestId('dst-freeze', {}, LONG)).toHaveTextContent('夏令时切换中，请 09:00 后再批');
  expect(within(ov).getByTestId('change-sales')).toBeDisabled();
});

const ARCHIVE = {
  applicationId: 70, version: 2, status: 'APPROVED', docType: 'ID_CARD', last4: '1234', submittedAt: '2026-12-08T10:00:00', decidedAt: '2026-12-08T11:00:00',
  decidedByName: '客服小王', rejectCount: 1, fullName: '客户7', address: null, phone: null, purgedAt: null, verifiedAt: '2026-12-08T11:00:00', verifiedByName: '客服小王',
};
/** 客服：看 KYC、看完整证件号、重置驳回次数、撤销认证 */
const CS = { ...ME, name: '客服小王', perms: ['KH-01', 'KH-02', 'KH-03', 'KH-04', 'KH-05', 'KH-13', 'KH-15'], dataScope: 'ALL' };

test('AC-36-01 档案 KYC 资料块：证件号默认只显示后 4 位；有 KH-03 点"看完整号码"→ POST doc-no，显示完整号码和"已记审计"；没有 KH-03 不给按钮', async () => {
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: ARCHIVE }),
    '/api/admin/kyc/customers/7/doc-no': () => json({ docNo: '110101199001011234' }),
  }, CS);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-kyc', {}, LONG);
  expect(await within(card).findByTestId('kyc-docno', {}, LONG)).toHaveTextContent('**** **** 1234');
  expect(card).toHaveTextContent('已认证');
  expect(within(card).getByTestId('kyc-verified')).toHaveTextContent('2026-12-08 11:00:00 · 客服小王');
  const user = setupUser();
  await user.click(within(card).getByTestId('kyc-docno-show'));
  await waitFor(() => expect(within(card).getByTestId('kyc-docno')).toHaveTextContent('110101199001011234'), LONG);
  expect(within(card).getByTestId('kyc-docno-audited')).toHaveTextContent('已记审计');
  expect(f.mock.calls.filter(([u, i]) => u === '/api/admin/kyc/customers/7/doc-no' && (i as RequestInit).method === 'POST')).toHaveLength(1);
});

test('AC-36-01 看完整号码 30 秒后自动收起，回到只显示后 4 位', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true });
  try {
    loggedIn({
      '/api/admin/customers/7': () => json(DETAIL),
      '/api/admin/kyc/customers/7/archive': () => json({ kyc: ARCHIVE }),
      '/api/admin/kyc/customers/7/doc-no': () => json({ docNo: '110101199001011234' }),
    }, CS);
    renderAt('/customers/7');
    const card = await screen.findByTestId('cust-kyc', {}, LONG);
    const btn = await within(card).findByTestId('kyc-docno-show', {}, LONG);
    btn.click();
    await waitFor(() => expect(within(card).getByTestId('kyc-docno')).toHaveTextContent('110101199001011234'), LONG);
    await vi.advanceTimersByTimeAsync(30_000);
    await waitFor(() => expect(within(card).getByTestId('kyc-docno')).toHaveTextContent('**** **** 1234'), LONG);
    expect(within(card).queryByTestId('kyc-docno-audited')).toBeNull();
  } finally {
    vi.useRealTimers();
  }
});

test('AC-02-02 档案"撤销认证…"（KH-13，客户已认证才有）：写原因、勾确认 → POST revoke 带原因 → 提示已撤销；没有 KH-13 不给按钮', async () => {
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: ARCHIVE }),
    '/api/admin/kyc/customers/7/revoke': () => json({ ok: true }),
  }, CS);
  const { unmount } = renderAt('/customers/7');
  const user = setupUser();
  await user.click(await screen.findByTestId('kyc-revoke', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('撤销后客户回到"已注册"');
  await user.click(within(dialog).getByRole('button', { name: '确认撤销' }));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('原因必填');
  expect(bodyOf(f, '/api/admin/kyc/customers/7/revoke')).toEqual([]);
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '证件是别人的');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认撤销' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已撤销认证');
  expect(bodyOf(f, '/api/admin/kyc/customers/7/revoke')).toEqual([{ reason: '证件是别人的' }]);
  unmount();
  loggedIn({ '/api/admin/customers/7': () => json(DETAIL), '/api/admin/kyc/customers/7/archive': () => json({ kyc: ARCHIVE }) }, { ...CS, perms: ['KH-01', 'KH-02', 'KH-05'] });
  renderAt('/customers/7');
  await screen.findByTestId('cust-kyc', {}, LONG);
  expect(screen.queryByTestId('kyc-revoke')).toBeNull();
  expect(screen.queryByTestId('kyc-docno-show')).toBeNull();
  expect(screen.queryByTestId('kyc-reset')).toBeNull();
});

test('AC-02-07 档案"重置驳回次数"（KH-04，认证已锁或驳回过才有）：确认 → POST reset-reject → 提示已重置、重取 KYC 资料', async () => {
  let n = 0;
  const f = loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, kycLocked: true, kycVerifiedAt: null }),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: n++ === 0 ? { ...ARCHIVE, status: 'REJECTED', rejectCount: 3, verifiedAt: null } : { ...ARCHIVE, status: 'REJECTED', rejectCount: 0, verifiedAt: null } }),
    '/api/admin/kyc/customers/7/reset-reject': () => json({ ok: true }),
  }, CS);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-kyc', {}, LONG);
  expect(await within(card).findByTestId('kyc-rejects', {}, LONG)).toHaveTextContent('3');
  expect(card).toHaveTextContent('认证已锁');
  expect(screen.queryByTestId('kyc-revoke')).toBeNull();
  const user = setupUser();
  await user.click(within(card).getByTestId('kyc-reset'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  await user.click(within(dialog).getByRole('button', { name: '重置驳回次数' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已重置驳回次数');
  expect(f.mock.calls.filter(([u, i]) => u === '/api/admin/kyc/customers/7/reset-reject' && (i as RequestInit).method === 'POST')).toHaveLength(1);
  await waitFor(() => expect(within(card).getByTestId('kyc-rejects')).toHaveTextContent('0'), LONG);
});

test('AC-36-09 档案"清理证件资料…"（KH-18）：原因必填、勾确认 → POST purge 带原因 → 提示清理了几个文件；之后写"已清理"、留"曾认证"、不再给看完整号码和清理按钮', async () => {
  let purged = false;
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: purged ? { ...ARCHIVE, last4: null, purgedAt: '2026-12-16T09:00:00' } : ARCHIVE }),
    '/api/admin/kyc/customers/7/purge': () => {
      purged = true;
      return json({ files: 4 });
    },
  }, { ...CS, perms: [...CS.perms, 'KH-18'] });
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-kyc', {}, LONG);
  const user = setupUser();
  await user.click(await within(card).findByTestId('kyc-purge', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('保留"曾认证"记录');
  await user.click(within(dialog).getByRole('button', { name: '确认清理' }));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('原因必填');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '销户满 5 年');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认清理' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已清理证件资料（4 个文件）');
  expect(bodyOf(f, '/api/admin/kyc/customers/7/purge')).toEqual([{ reason: '销户满 5 年' }]);
  expect(await within(card).findByTestId('kyc-purged', {}, LONG)).toHaveTextContent('证件资料已于 2026-12-16 09:00:00 被清理');
  expect(within(card).getByTestId('kyc-verified')).toHaveTextContent('2026-12-08 11:00:00 · 客服小王');
  expect(within(card).queryByTestId('kyc-docno-show')).toBeNull();
  expect(within(card).queryByTestId('kyc-purge')).toBeNull();
});

test('AC-15-02 档案顶上 MT5 侧修改黄条：每条写登录号、改了什么、从什么改成什么、发现时间，"crm 已照 MT5 同步"', async () => {
  loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, mt5Changes: [{ login: 5100231, kind: 'LEVERAGE', before: '100', after: '500', detectedAt: '2026-12-15T08:00:00' }] }),
  }, SL);
  renderAt('/customers/7');
  const bar = await screen.findByTestId('mt5-changes', {}, LONG);
  expect(bar).toHaveTextContent('MT5 侧修改：5100231 的杠杆从 100 改成 500（2026-12-15 08:00:00 发现）；crm 已照 MT5 同步');
  expect(bar.querySelector('.ant-alert-warning')).not.toBeNull();
});

test('B6-9 LB-2（AC-35-06 L1）客户列表按注册时间：首次请求就带 span=30d（前端显式发，后端不带时间参数不筛）、下拉显示"近 30 天"；选"近 7 天"发 span=7d', async () => {
  const S7 = '/api/admin/customers?size=10&span=7d';
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2)], { total: 2 })),
    [S7]: () => json(page([row(1)], { total: 1 })),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  await screen.findByText('客户2', {}, LONG);
  expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?'))[0]).toBe(LIST);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(screen.queryByText('客户2')).toBeNull(), LONG);
  expect(calls(f)).toContain(S7);
});

test('B6-9 #123 审查：后端回的起止写在列表上方（范围提示）；选"自定义"但没填日期时仍发默认 span=30d（不发不带时间的请求，后端会不筛、返回全部历史）', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2)], { total: 2, stats: { verified: 0, from: '2026-11-10', to: '2026-12-09' } })),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  await screen.findByText('客户2', {}, LONG);
  expect(await screen.findByTestId('range-hint', {}, LONG)).toHaveTextContent('2026-11-10 至 2026-12-09');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('自定义', {}, LONG));
  await screen.findByPlaceholderText('开始日期', {}, LONG);
  const list = calls(f).filter((u) => u.startsWith('/api/admin/customers?'));
  for (const u of list) expect(u, '每个列表请求都带时间参数').toMatch(/[?&](span|from|to)=/);
});

test('B6-9 #123 审查：选"近 7 天"没有结果 → "没有符合筛选的结果"，点"清除筛选"回到近 30 天（再发 span=30d）；没有筛选的空列表说明只显示所选时间段', async () => {
  const S7 = '/api/admin/customers?size=10&span=7d';
  let first = true;
  const f = loggedIn({
    [LIST]: () => {
      const r = first ? page([row(1)], { total: 1 }) : page([], { total: 0 });
      first = false;
      return json(r);
    },
    [S7]: () => json(page([], { total: 0 })),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '日期范围' }));
  await user.click(await screen.findByTitle('近 7 天', {}, LONG));
  await user.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?')).slice(-1)[0]).toBe(LIST), LONG);
  expect(screen.getByRole('combobox', { name: '日期范围' }).closest('.ant-select')).toHaveTextContent('近 30 天');
  expect(await screen.findByTestId('empty-span', {}, LONG)).toHaveTextContent('只显示所选时间段');
});

test('返回体按权限点分块：销售主管（KH-01、KH-02，没有 KH-15、KH-05）看档案，交易账号块、MT5 改动黄条、KYC 审核结果那几行都不显示；证件号后 4 位照常', async () => {
  // 预置角色"销售主管"的真实权限点（presetRoles / V3）；接口就算多给了也不显示
  const SLM = { ...ME, name: '主管李四', perms: ['KH-01', 'KH-02', 'KH-10', 'KH-14', 'XS-01', 'XS-03'], dataScope: 'TEAM' };
  loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, mt5Changes: [{ login: 5100231, kind: 'LEVERAGE', before: '100', after: '500', detectedAt: '2026-12-15T08:00:00' }] }),
    '/api/admin/kyc/customers/7/archive': () => json({ kyc: ARCHIVE }),
  }, SLM);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-kyc', {}, LONG);
  expect(await within(card).findByTestId('kyc-docno', {}, LONG)).toHaveTextContent('**** **** 1234');
  expect(within(card).queryByTestId('kyc-verified')).toBeNull();
  expect(within(card).queryByTestId('kyc-rejects')).toBeNull();
  expect(card).not.toHaveTextContent('已认证');
  expect(card).not.toHaveTextContent('客服小王');
  expect(screen.queryByTestId('cust-accounts')).toBeNull();
  expect(screen.queryByTestId('mt5-changes')).toBeNull();
  expect(document.body).not.toHaveTextContent('5100231');
});

test('B6-11a 客户档案：有 KH-08 / KH-09 看到登录记录（失败带原因、国家设备没存显示"—"、再看 20 条带 next）和操作记录（审计 + 资金流水）；没有的两块都不显示、不发请求', async () => {
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-08', 'KH-09'], dataScope: 'ALL' };
  const login = (ip: string, ok: boolean, reason: string | null) => ({ at: '2026-12-21 10:00:00', ip, country: null, device: null, ok, reason });
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/login-logs?size=20': () => json({ items: [login('203.0.113.9', false, 'WRONG_PASSWORD')], total: 2, next: 'c1' }),
    '/api/admin/customers/7/login-logs?size=20&after=c1': () => json({ items: [login('203.0.113.8', true, null)], total: 2, next: null }),
    '/api/admin/customers/7/activity?size=20': () => json({
      items: [
        { at: '2026-12-21 11:00:00', source: 'AUDIT', actorName: '客服C', category: '客户资料', action: '打标签', objectType: 'customer', objectId: '7' },
        { at: '2026-12-21 09:00:00', source: 'FUND', actorName: null, category: '资金', action: null, objectType: 'fund_tx', objectId: '55', txNo: 'WD-1', txType: 'WITHDRAW', amount: 12.34, status: 'DONE' },
      ],
      total: 2,
      next: null,
    }),
  }, CS);
  renderAt('/customers/7');
  const lg = await screen.findByTestId('cust-login-log', {}, LONG);
  expect(await within(lg).findByText('203.0.113.9', {}, LONG)).toBeInTheDocument();
  expect(lg).toHaveTextContent('失败密码错误');
  expect(lg).toHaveTextContent('保留 180 天');
  const user = setupUser();
  await user.click(within(lg).getByRole('button', { name: '再看 20 条' }));
  expect(await within(lg).findByText('203.0.113.8', {}, LONG)).toBeInTheDocument();
  const ac = await screen.findByTestId('cust-activity', {}, LONG);
  expect(await within(ac).findByText(/WD-1/, {}, LONG)).toBeInTheDocument();
  expect(ac).toHaveTextContent('客服C');
  expect(ac).toHaveTextContent('系统');
  expect(f.mock.calls.some(([u]) => String(u).includes('/login-logs'))).toBe(true);
});

test('crm-regression-fix-b#1 第 17 项：英文界面客户档案操作记录的经办人——系统（含"系统·定时器"）写英文、资金流水写 System，员工照写名字', async () => {
  await i18n.changeLanguage('en');
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-08', 'KH-09'], dataScope: 'ALL' };
  loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/login-logs?size=20': () => json({ items: [], total: 0, next: null }),
    '/api/admin/customers/7/activity?size=20': () => json({
      items: [
        { at: '2026-12-21 11:00:00', source: 'AUDIT', actorType: 'STAFF', actorName: 'Lin', category: '客户资料', action: '打标签', objectType: 'customer', objectId: '7' },
        { at: '2026-12-21 10:00:00', source: 'AUDIT', actorType: 'SYSTEM', actorName: '系统·定时器', category: '客户资料', action: '打标签', objectType: 'customer', objectId: '7' },
        { at: '2026-12-21 09:00:00', source: 'FUND', actorType: null, actorName: null, category: '资金', action: null, objectType: 'fund_tx', objectId: '55', txNo: 'WD-1', txType: 'WITHDRAW', amount: 12.34, status: 'DONE' },
      ],
      total: 3,
      next: null,
    }),
  }, CS);
  renderAt('/customers/7');
  const ac = await screen.findByTestId('cust-activity', {}, LONG);
  expect(await within(ac).findByText(/WD-1/, {}, LONG)).toBeInTheDocument();
  const actors = within(ac).getAllByRole('row').slice(1).map((r) => r.querySelectorAll('td')[1]?.textContent);
  expect(actors[0]).toBe('Lin');
  expect(actors[1]).not.toMatch(/[\u4e00-\u9fff]/);
  expect(actors[1]).toMatch(/^System/);
  expect(actors[2]).toBe('System');
});

test('B6-11a 客户档案：没有 KH-08 / KH-09（销售）不显示登录记录、操作记录，也不发这两个请求', async () => {
  const f = loggedIn({ '/api/admin/customers/7': () => json(DETAIL) }, SL);
  renderAt('/customers/7');
  await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.queryByTestId('cust-login-log')).toBeNull();
  expect(screen.queryByTestId('cust-activity')).toBeNull();
  expect(f.mock.calls.some(([u]) => /login-logs|activity/.test(String(u)))).toBe(false);
});

test('B6-11b 客户档案：客服禁用登录（KH-12★：原因必填 + 勾确认才发、发 trim 后的原因）；出金地址（KH-06）看得到，没有 KH-07 没有"停用…"；备注（KH-10）空的拦下、保存发 trim 后的内容并重取', async () => {
  const CS2 = { ...ME, name: '客服C', perms: ['KH-01', 'KH-06', 'KH-10', 'KH-12'], dataScope: 'ALL' };
  let notes = 0;
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/withdraw-addresses': () => json({ items: [{ ref: 11, chain: 'TRC20', address: 'Tvd9ER…eSZv', firstUsedAt: '2026-12-01 10:00:00', blocked: false }] }),
    '/api/admin/customers/7/notes?size=20': () => json(notes++ === 0 ? { items: [], total: 0, next: null } : { items: [{ id: 1, staffName: '客服C', content: '客户要求周末不打电话', at: '2026-12-22 10:00:00' }], total: 1, next: null }),
    '/api/admin/customers/7/notes': () => json({ id: 1 }),
    '/api/admin/customers/7/disable': () => json({ status: 'DISABLED' }),
  }, CS2);
  renderAt('/customers/7');
  const ad = await screen.findByTestId('cust-address', {}, LONG);
  expect(await within(ad).findByText('Tvd9ER…eSZv', {}, LONG)).toBeInTheDocument();
  expect(within(ad).queryByTestId('addr-block')).toBeNull();
  expect(ad).toHaveTextContent('没有银行账户');
  const user = setupUser();
  const note = await screen.findByTestId('cust-note', {}, LONG);
  expect(await within(note).findByText('还没有备注。', {}, LONG)).toBeInTheDocument();
  await user.click(within(note).getByTestId('note-save'));
  expect(within(note).getByText('备注不能为空')).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/customers/7/notes')).toEqual([]);
  await user.type(within(note).getByTestId('note-in'), '  客户要求周末不打电话  ');
  await user.click(within(note).getByTestId('note-save'));
  expect(await within(note).findByText('客户要求周末不打电话', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/customers/7/notes')).toEqual([{ content: '客户要求周末不打电话' }]);

  await user.click(screen.getByTestId('cust-disable'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('不动 MT5 账号和资金');
  await user.click(within(dialog).getByRole('button', { name: '确认禁用' }));
  expect(await within(dialog).findByTestId('modal-error', {}, LONG)).toHaveTextContent('原因必填');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), ' 客户要求注销 ');
  await user.click(within(dialog).getByRole('button', { name: '确认禁用' }));
  expect(bodyOf(f, '/api/admin/customers/7/disable')).toEqual([]);
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认禁用' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已禁用登录');
  expect(bodyOf(f, '/api/admin/customers/7/disable')).toEqual([{ reason: '客户要求注销' }]);
});

test('B6-11b 客户档案：财务（KH-06 + KH-07★）停用出金地址——二次确认 + 原因，发链和地址，重取后显示"已停用"、没有按钮；已禁用的客户不显示"禁用登录…"', async () => {
  const FN = { ...ME, name: '财务F', perms: ['KH-01', 'KH-06', 'KH-07', 'KH-12'], dataScope: 'ALL' };
  let n = 0;
  const row = { ref: 21, chain: 'ERC20', address: '0x5290…9EE7', firstUsedAt: '2026-12-01 10:00:00' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, status: 'DISABLED' }),
    '/api/admin/customers/7/withdraw-addresses': () => json({ items: [{ ...row, blocked: n++ > 0 }] }),
    '/api/admin/customers/7/withdraw-addresses/block': () => json({ blocked: true }),
  }, FN);
  renderAt('/customers/7');
  const ad = await screen.findByTestId('cust-address', {}, LONG);
  const user = setupUser();
  await user.click(await within(ad).findByTestId('addr-block', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('在途的出金不受影响');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '疑似盗号');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认停用' }));
  expect(await within(ad).findByText('已停用', {}, LONG)).toBeInTheDocument();
  expect(within(ad).queryByTestId('addr-block')).toBeNull();
  // crm-scope-fix#1（#144 审查 🟡3）：按 ref 停用，不发地址
  expect(bodyOf(f, '/api/admin/customers/7/withdraw-addresses/block')).toEqual([{ ref: 21, reason: '疑似盗号' }]);
  expect(screen.queryByTestId('cust-disable')).toBeNull();
  expect(screen.getByTestId('cust-unban')).toBeInTheDocument();
  expect(screen.queryByTestId('cust-note')).toBeNull();
});

test('B6-11b 客户档案：已禁用的客户，客服看到"解禁…"（替换"禁用登录…"）；弹窗写出禁用时间、经办人、原因和解禁后回到哪个状态；原因 + 勾确认才发；没有 KH-12（运营）没有按钮（AC-01-68 / 70）', async () => {
  const CS3 = { ...ME, name: '客服C', perms: ['KH-01', 'KH-12'], dataScope: 'ALL' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, status: 'DISABLED' }),
    '/api/admin/customers/7/disable-info': () => json({ status: 'DISABLED', verified: true, disabled: { at: '2026-12-20 09:00:00', actorName: '客服S1', reason: '疑似盗号' } }),
    '/api/admin/customers/7/enable': () => json({ status: 'ACTIVE' }),
  }, CS3);
  const { unmount } = renderAt('/customers/7');
  const user = setupUser();
  expect(screen.queryByTestId('cust-disable')).toBeNull();
  await user.click(await screen.findByTestId('cust-unban', {}, LONG));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(await within(dialog).findByTestId('unban-info', {}, LONG)).toHaveTextContent('禁用于 2026-12-20 09:00:00，经办人 客服S1，原因：疑似盗号');
  expect(dialog).toHaveTextContent('状态回到「已认证」');
  expect(dialog).toHaveTextContent('不通知客户');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '客户已核实身份');
  await user.click(within(dialog).getByRole('button', { name: '确认解禁' }));
  expect(bodyOf(f, '/api/admin/customers/7/enable')).toEqual([]);
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '确认解禁' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('已解禁');
  expect(bodyOf(f, '/api/admin/customers/7/enable')).toEqual([{ reason: '客户已核实身份' }]);
  unmount();
  loggedIn({ '/api/admin/customers/7': () => json({ ...DETAIL, status: 'DISABLED' }) }, OP);
  renderAt('/customers/7');
  await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.queryByTestId('cust-unban')).toBeNull();
});

test('B6-11b 客户档案：没有 KH-06 / KH-10 / KH-12（销售）不显示出金地址、备注、禁用登录，也不发这些请求', async () => {
  const f = loggedIn({ '/api/admin/customers/7': () => json(DETAIL) }, SL);
  renderAt('/customers/7');
  await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.queryByTestId('cust-address')).toBeNull();
  expect(screen.queryByTestId('cust-note')).toBeNull();
  expect(screen.queryByTestId('cust-disable')).toBeNull();
  expect(f.mock.calls.some(([u]) => /withdraw-addresses|notes/.test(String(u)))).toBe(false);
});

test('B6-11c 客户档案：有 KH-17 看到划转 / 互转（默认近 30 天显式发、统计、钱现在在哪）；点单号块内展开详情，互转列两张子单；没有 ZJ-01 写"把单号发给财务"、不给跳转', async () => {
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-17'], dataScope: 'ALL' };
  const parent = { id: 31, txNo: 'X2612040003', type: 'TRANSFER_PARENT', status: 'PARTIAL', login: 5100288, toLogin: 5100231, leg: null, amount: 150, mt5Deal: null, reason: null, at: '2026-12-21 10:00:00' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': () => json({
      items: [parent, { id: 30, txNo: 'T2612070027', type: 'WALLET_TO_MT5', status: 'MANUAL', login: 5100231, toLogin: null, leg: null, amount: 1000, mt5Deal: null, reason: null, at: '2026-12-20 09:15:02' }],
      total: 2, next: null, stats: { count: 2, amount: 1150, running: 1, failed: 1, from: '2026-11-22', to: '2026-12-21' },
    }),
    '/api/admin/customers/7/transfers/31': () => json({ ...parent, children: [
      { id: 32, txNo: 'T2612040011', type: 'TRANSFER_CHILD', status: 'DONE', login: 5100288, toLogin: null, leg: 1, amount: 150, mt5Deal: '88116502', reason: null, at: '2026-12-21 10:00:00' },
      { id: 33, txNo: 'T2612040012', type: 'TRANSFER_CHILD', status: 'FAILED', login: null, toLogin: 5100231, leg: 2, amount: 150, mt5Deal: null, reason: null, at: '2026-12-21 10:00:00' },
    ] }),
  }, CS);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  expect(await within(card).findByText('X2612040003', {}, LONG)).toBeInTheDocument();
  expect(within(card).getByTestId('xf-stats')).toHaveTextContent('笔数 2');
  expect(card).toHaveTextContent('第 1 段完成、第 2 段被拒：钱在钱包可用，没进 5100231');
  expect(card).toHaveTextContent('30 分钟仍查不到，已转财务人工核对；客户看到"处理中"');
  expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/customers/7/transfers?size=20&span=30d')).toBe(true);
  const user = setupUser();
  await user.click(within(card).getByRole('button', { name: 'X2612040003' }));
  const det = await within(card).findByTestId('xf-detail', {}, LONG);
  expect(await within(det).findByText('T2612040012', {}, LONG)).toBeInTheDocument();
  expect(det).toHaveTextContent('CRM#X2612040003');
  expect(det).toHaveTextContent('部分完成');
  expect(within(det).getByTestId('xf-nozj')).toHaveTextContent('ZJ-01');
  expect(within(det).queryByTestId('xf-go')).toBeNull();
  expect(f.mock.calls.some(([u]) => String(u).startsWith('/api/admin/funds/transfers'))).toBe(false);
});

test('客户档案划转块：第一次加载还没回来时显示骨架、不渲染只有表头的空表（#171 e2e：加载中的空表在 390 宽下表头被挤到 44px）；回来是空就显示空状态，有行才出表', async () => {
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-17'], dataScope: 'ALL' };
  let release: (r: Response) => void = () => {};
  const pending = new Promise<Response>((res) => { release = res; });
  loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': () => pending,
  }, CS);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  expect(await within(card).findByTestId('xf-loading', {}, LONG)).toBeInTheDocument();
  expect(card.querySelector('table')).toBeNull();
  expect(within(card).queryByRole('columnheader')).toBeNull();
  release(json({ items: [], total: 0, next: null, stats: { count: 0, amount: 0, running: 0, failed: 0, from: '2026-11-22', to: '2026-12-21' } }));
  expect(await within(card).findByText('这位客户还没有划转或互转。客户在门户"资金 · 划转"里操作后，记录会出现在这里，不用刷新。', {}, LONG)).toBeInTheDocument();
  expect(within(card).queryByTestId('xf-loading')).toBeNull();
  expect(card.querySelector('table')).toBeNull();
});

test('B6-11c 客户档案：财务（KH-17 + ZJ-01）详情里有"在资金管理打开这张单"；运营没有 KH-17 不显示这块、也不发请求', async () => {
  const FN = { ...ME, name: '财务F', perms: ['KH-01', 'KH-17', 'ZJ-01'], dataScope: 'ALL' };
  const row = { id: 30, txNo: 'T2612070027', type: 'WALLET_TO_MT5', status: 'DONE', login: 5100231, toLogin: null, leg: null, amount: 1000, mt5Deal: '88119871', reason: null, at: '2026-12-20 09:15:02' };
  loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': () => json({ items: [row], total: 1, next: null, stats: { count: 1, amount: 1000, running: 0, failed: 0, from: '2026-11-22', to: '2026-12-21' } }),
    '/api/admin/customers/7/transfers/30': () => json(row),
  }, FN);
  const { unmount } = renderAt('/customers/7');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  const user = setupUser();
  await user.click(await within(card).findByRole('button', { name: 'T2612070027' }, LONG));
  const det = await within(card).findByTestId('xf-detail', {}, LONG);
  expect(await within(det).findByTestId('xf-go', {}, LONG)).toHaveTextContent('在资金管理打开这张单');
  expect(within(det).getByTestId('xf-go').getAttribute('href')).toBe('/funds?tab=transfer&no=T2612070027');
  expect(det).toHaveTextContent('88119871');
  unmount();
  const f = loggedIn({ '/api/admin/customers/7': () => json(DETAIL) }, OP);
  renderAt('/customers/7');
  await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.queryByTestId('cust-transfers')).toBeNull();
  expect(f.mock.calls.some(([u]) => /transfers/.test(String(u)))).toBe(false);
});

test('B6-11c #148 审查：有更早的处理中单时上方提示"另有 N 条"，点"看全部"改发 span=all；没有 KH-15 时登录号显示"—"', async () => {
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-17'], dataScope: 'ALL' };
  const row = { id: 30, txNo: 'T2612070027', type: 'WALLET_TO_MT5', status: 'DONE', login: null, toLogin: null, leg: null, amount: 10, mt5Deal: null, reason: null, at: '2026-12-20 09:15:02' };
  const old = { ...row, id: 29, txNo: 'T2610010001', status: 'MANUAL', at: '2026-10-01 09:00:00' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': () => json({ items: [row], total: 1, next: null, stats: { count: 1, amount: 10, running: 1, failed: 0, olderOpen: 1, from: '2026-11-22', to: '2026-12-21' } }),
    '/api/admin/customers/7/transfers?size=20&span=all': () => json({ items: [row, old], total: 2, next: null, stats: { count: 2, amount: 20, running: 1, failed: 0, olderOpen: 0, from: '2025-12-22', to: '2026-12-21' } }),
  }, CS);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  const older = await within(card).findByTestId('xf-older', {}, LONG);
  expect(older).toHaveTextContent('另有 1 条更早的处理中 / 待人工单');
  expect(card).toHaveTextContent('钱包 → —');
  const user = setupUser();
  await user.click(within(older).getByRole('button', { name: '看全部' }));
  expect(await within(card).findByText('T2610010001', {}, LONG)).toBeInTheDocument();
  expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/customers/7/transfers?size=20&span=all')).toBe(true);
  expect(within(card).queryByTestId('xf-older')).toBeNull();
});

test('crm-proto-gap-2 H6 客户列表：统计卡今日新增 / 已入金 / 钱包余额合计是后端按当前筛选算的（不是本页数）；每行 MT5 账号数、钱包余额；按来源、国家、上级 IB 筛按名字发', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1, { mtAccounts: 2, walletBalance: '1250.00' }), row(2, { mtAccounts: 0, walletBalance: '0.00' })],
      { total: 40, stats: { verified: 1, todayNew: 7, funded: 23, walletSum: '98765.43' } })),
    [`${LIST}&source=PROMO_CODE`]: () => json(page([row(3)], { stats: { verified: 0, todayNew: 1, funded: 0, walletSum: '0.00' } })),
    [`${LIST}&source=PROMO_CODE&country=TH`]: () => json(page([row(4)], { stats: { verified: 0, todayNew: 0, funded: 0, walletSum: '0.00' } })),
    [`${LIST}&source=PROMO_CODE&country=TH&parentIb=C8M3QZ7KD2X6`]: () => json(page([], { stats: { verified: 0, todayNew: 0, funded: 0, walletSum: '0.00' } })),
    [TAGS]: tags,
    [SALES]: sales,
  }, OP);
  renderAt('/customers');
  expect(await screen.findByTestId('kpi-today-new', {}, LONG)).toHaveTextContent('7');
  expect(screen.getByTestId('kpi-today-new')).toHaveTextContent('今日新增');
  expect(screen.getByTestId('kpi-funded')).toHaveTextContent('已入金23');
  expect(screen.getByTestId('kpi-wallet-sum')).toHaveTextContent('98,765.43');
  const table = await screen.findByRole('table', {}, LONG);
  const r1 = (await within(table).findByText('客户1', {}, LONG)).closest('tr') as HTMLElement;
  expect(within(r1).getByTestId('cust-mt-accounts')).toHaveTextContent('2');
  expect(within(r1).getByTestId('cust-wallet')).toHaveTextContent('1,250.00');
  const r2 = within(table).getByText('客户2').closest('tr') as HTMLElement;
  expect(within(r2).getByTestId('cust-mt-accounts')).toHaveTextContent('0');
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '来源' }));
  await user.click(await screen.findByTitle('推广码', {}, LONG));
  await screen.findByText('客户3', {}, LONG);
  expect(screen.getByTestId('kpi-today-new')).toHaveTextContent('1');
  await user.type(screen.getByLabelText('国家代码'), ' TH {Enter}');
  await screen.findByText('客户4', {}, LONG);
  await user.type(screen.getByLabelText('上级 IB 客户号'), 'C8M3QZ7KD2X6{Enter}');
  await screen.findByTestId('empty-filtered', {}, LONG);
  expect(calls(f)).toContain(`${LIST}&source=PROMO_CODE&country=TH&parentIb=C8M3QZ7KD2X6`);
});

test('crm-proto-gap-2 新 13：按"无效推广码"筛按 badPromo=true 发；档案里显示填的原文和原因（中文），没有就不显示这一项', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1), row(2)], { stats: { verified: 0, todayNew: 0, funded: 0, walletSum: '0.00' } })),
    [`${LIST}&badPromo=true`]: () => json(page([row(5)], { stats: { verified: 0, todayNew: 0, funded: 0, walletSum: '0.00' } })),
    '/api/admin/customers/7': () => json({ ...DETAIL, promoCode: null, refSource: 'NATURAL', badPromoCode: 'ＩＢ１２３', badPromoReason: 'BAD_FORMAT' }),
    '/api/admin/customers/8': () => json({ ...DETAIL, id: 8, badPromoCode: null, badPromoReason: null }),
    [TAGS]: tags,
    [SALES]: sales,
  }, { ...OP, perms: ['KH-01', 'KH-02', 'KH-11'] });
  renderAt('/customers');
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '无效推广码' }));
  await user.click(await screen.findByTitle('只看注册时带了无效推广码的', {}, LONG));
  await screen.findByText('客户5', {}, LONG);
  expect(screen.queryByText('客户1')).toBeNull();
  expect(calls(f)).toContain(`${LIST}&badPromo=true`);
  cleanup();
  renderAt('/customers/7');
  const ov = await screen.findByTestId('cust-overview', {}, LONG);
  expect(within(ov).getByTestId('cust-bad-promo')).toHaveTextContent('ＩＢ１２３ · 格式不对（全角、中间有空格等）');
  cleanup();
  renderAt('/customers/8');
  await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.queryByTestId('cust-bad-promo')).toBeNull();
});

test('crm-regression-fix-b 🟡16：客户没填姓名时列表不把客户号写两遍（名字位置写"（未填姓名）"，客户号只在下一行）', async () => {
  loggedIn({ [LIST]: () => json(page([row(1, { name: null })])), [TAGS]: tags }, SL);
  renderAt('/customers');
  const link = await screen.findByRole('link', { name: '（未填姓名）' });
  const cell = link.closest('td, .dl-card') as HTMLElement;
  expect(cell.textContent?.split('KH-20261209-0001').length).toBe(2);
});

test('crm-a-batch#2（遗留资金 B6-11c ①②③⑤⑥⑦）：网址带 ?xfer=单号直接打开详情（人工处理人和原因、已归还欠款金额）；状态筛选、关键字、每页条数都发给后端；时间悬停看本地时间；没有 KH-17 的在概况里写"你的角色看不到"', async () => {
  const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-15', 'KH-17', 'ZJ-01'], dataScope: 'ALL' };
  const parent = { id: 31, txNo: 'X2612040003', type: 'TRANSFER_PARENT', status: 'PARTIAL_DEBT_REPAID', login: 5100288, toLogin: 5100231, leg: null, amount: 150, mt5Deal: null,
    reason: null, at: '2026-12-21 10:00:00', atUtc: '2026-12-21T08:00:00Z', debtRepaid: 40 };
  const page = (items: unknown[]) => () => json({ items, total: items.length, next: null, stats: { count: items.length, amount: 150, running: 0, failed: 1, from: '2026-11-22', to: '2026-12-21' } });
  const f = loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': page([parent]),
    '/api/admin/customers/7/transfers?size=20&status=PARTIAL_DEBT_REPAID&span=30d': page([parent]),
    '/api/admin/customers/7/transfers?size=20&status=PARTIAL_DEBT_REPAID&q=T2612040012&span=30d': page([parent]),
    '/api/admin/customers/7/transfers?size=50&status=PARTIAL_DEBT_REPAID&q=T2612040012&span=30d': page([parent]),
    '/api/admin/customers/7/transfers/no/X2612040003': () => json({ ...parent, manual: null, children: [
      { id: 32, txNo: 'T2612040011', type: 'TRANSFER_CHILD', status: 'DONE', login: 5100288, toLogin: null, leg: 1, amount: 150, mt5Deal: '88116502', reason: null, at: '2026-12-21 10:00:00', manual: null },
      { id: 33, txNo: 'T2612040012', type: 'TRANSFER_CHILD', status: 'FAILED', login: null, toLogin: 5100231, leg: 2, amount: 150, mt5Deal: null, reason: null, at: '2026-12-21 10:00:00',
        manual: { at: '2026-12-21 10:30:00', actorName: '财务丙', reason: 'MT5 查无此单', action: 'FAILED' } },
    ] }),
  }, CS);
  const { unmount } = renderAt('/customers/7?xfer=X2612040003');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  const det = await within(card).findByTestId('xf-detail', {}, LONG);
  expect(det).toHaveTextContent('先还了欠款 40，没转入 5100231');
  expect(det).toHaveTextContent('财务丙 于 2026-12-21 10:30:00 标失败：MT5 查无此单');
  expect(within(det).getByTestId('xf-manual')).toHaveTextContent('—');
  expect(within(det).getByTestId('xf-go').getAttribute('href')).toBe('/funds?tab=transfer&no=X2612040003');
  expect(within(card).getAllByTestId('xf-at')[0].getAttribute('title')).toMatch(/^你的本地时间：/);
  expect(screen.queryByTestId('cust-cannot-see')).toBeNull();

  const user = setupUser();
  await user.click(within(card).getByRole('combobox', { name: '状态' }));
  await pickOption('部分完成·已归还欠款');
  await waitFor(() => expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/customers/7/transfers?size=20&status=PARTIAL_DEBT_REPAID&span=30d')).toBe(true), LONG);
  await user.type(within(card).getByRole('searchbox', { name: '单号、子单号、MT5 登录号' }), 'T2612040012{Enter}');
  await waitFor(() => expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/customers/7/transfers?size=20&status=PARTIAL_DEBT_REPAID&q=T2612040012&span=30d')).toBe(true), LONG);
  await user.click(within(card).getByRole('combobox', { name: '每页条数' }));
  await pickOption('每页 50 条');
  await waitFor(() => expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/customers/7/transfers?size=50&status=PARTIAL_DEBT_REPAID&q=T2612040012&span=30d')).toBe(true), LONG);
  await user.click(within(det).getByRole('button', { name: '收起' }));
  await waitFor(() => expect(within(card).queryByTestId('xf-detail')).toBeNull(), LONG);
  unmount();

  loggedIn({ '/api/admin/customers/7': () => json(DETAIL) }, OP);
  renderAt('/customers/7');
  expect(await screen.findByTestId('cust-cannot-see', {}, LONG)).toHaveTextContent('你的角色看不到：划转 / 互转');
});

/** 点开着的那个下拉里的选项 */
async function pickOption(title: string) {
  let el: HTMLElement | null = null;
  await waitFor(() => {
    el = document.querySelector(`.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option[title="${title}"]`);
    expect(el).not.toBeNull();
  }, LONG);
  await setupUser().click(el as unknown as HTMLElement);
}

// crm-latest-request#1：客户档案里按筛选 / 客户加载的块，旧回应后回来不盖掉新的
describe('crm-latest-request#1 客户档案块后发先至', () => {
  const xfRow = (id: number, txNo: string) => ({ id, txNo, type: 'WALLET_TO_MT5', status: 'DONE', login: 5100231, toLogin: null, leg: null, amount: 10, mt5Deal: null, reason: null, at: '2026-12-20 09:15:02' });
  const xfPage = (items: object[]) => json({ items, total: items.length, next: null, stats: { count: items.length, amount: 10, running: 0, failed: 0, from: '2026-11-22', to: '2026-12-21' } });

  test('划转块：进页面那次（近 30 天）后回来，不盖掉近 7 天的结果', async () => {
    const CS = { ...ME, name: '客服C', perms: ['KH-01', 'KH-17'], dataScope: 'ALL' };
    const g = gateFirst(() => xfPage([xfRow(1, 'T-OLD-0001')]));
    loggedIn({
      '/api/admin/customers/7': () => json(DETAIL),
      '/api/admin/customers/7/transfers?size=20&span=30d': g.handler,
      '/api/admin/customers/7/transfers?size=20&span=7d': () => xfPage([xfRow(2, 'T-NEW-0002')]),
    }, CS);
    renderAt('/customers/7');
    const card = await screen.findByTestId('cust-transfers', {}, LONG);
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    const user = setupUser();
    await user.click(within(card).getByRole('combobox', { name: '日期范围' }));
    await user.click(await screen.findByTitle('近 7 天', {}, LONG));
    expect(await within(card).findByText('T-NEW-0002', {}, LONG)).toBeInTheDocument();
    g.release();
    await settle();
    expect(within(card).getByText('T-NEW-0002')).toBeInTheDocument();
    expect(within(card).queryByText('T-OLD-0001')).toBeNull();
  });

  const addr = (ref: number, address: string) => ({ ref, chain: 'TRC20', address, firstUsedAt: '2026-12-01 10:00:00', blocked: false });
  test('出金地址块：换客户后，上一位客户的地址后回来不盖掉这一位的', async () => {
    const g = gateFirst(() => json({ items: [addr(1, 'TOLDADDRESS0001')] }));
    loggedIn({
      '/api/admin/customers/1/withdraw-addresses': g.handler,
      '/api/admin/customers/2/withdraw-addresses': () => json({ items: [addr(2, 'TNEWADDRESS0002')] }),
    }, ME);
    const { rerender } = render(<Providers><AddressCard customerId={1} canBlock={false} /></Providers>);
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    rerender(<Providers><AddressCard customerId={2} canBlock={false} /></Providers>);
    const card = screen.getByTestId('cust-address');
    await waitFor(() => expect(card).toHaveTextContent('TRC20'), LONG);
    const shown = card.textContent;
    g.release();
    await settle();
    expect(card.textContent).toBe(shown);
    expect(within(card).getAllByRole('row')).toHaveLength(2);
  });

  test('备注块：换客户后，上一位客户的备注后回来不盖掉这一位的', async () => {
    const g = gateFirst(() => json({ items: [{ id: 1, staffName: '客服C', content: '旧客户的备注', at: '2026-12-22 10:00:00' }], total: 1, next: null }));
    loggedIn({
      '/api/admin/customers/1/notes?size=20': g.handler,
      '/api/admin/customers/2/notes?size=20': () => json({ items: [{ id: 2, staffName: '客服C', content: '新客户的备注', at: '2026-12-22 10:00:00' }], total: 1, next: null }),
    }, ME);
    const { rerender } = render(<Providers><NoteCard customerId={1} /></Providers>);
    await waitFor(() => expect(g.calls()).toBe(1), LONG);
    rerender(<Providers><NoteCard customerId={2} /></Providers>);
    expect(await screen.findByText('新客户的备注', {}, LONG)).toBeInTheDocument();
    g.release();
    await settle();
    expect(screen.getByText('新客户的备注')).toBeInTheDocument();
    expect(screen.queryByText('旧客户的备注')).toBeNull();
  });
});

test('#327 审查 crm-review#57 🟡5：客户档案里划转详情读取出错按"资金"口径翻译（funds.err.STATE_CHANGED，不是通用的）', async () => {
  const FN = { ...ME, name: '财务F', perms: ['KH-01', 'KH-17', 'ZJ-01'], dataScope: 'ALL' };
  const row = { id: 30, txNo: 'T2612070027', type: 'WALLET_TO_MT5', status: 'DONE', login: 5100231, toLogin: null, leg: null, amount: 1000, mt5Deal: null, reason: null, at: '2026-12-20 09:15:02' };
  loggedIn({
    '/api/admin/customers/7': () => json(DETAIL),
    '/api/admin/customers/7/transfers?size=20&span=30d': () => json({ items: [row], total: 1, next: null, stats: { count: 1, amount: 1000, running: 0, failed: 0, from: '2026-11-22', to: '2026-12-21' } }),
    '/api/admin/customers/7/transfers/30': () => apiError(409, 'STATE_CHANGED', 'x'),
  }, FN);
  renderAt('/customers/7');
  const card = await screen.findByTestId('cust-transfers', {}, LONG);
  await setupUser().click(await within(card).findByRole('button', { name: 'T2612070027' }, LONG));
  expect(await within(card).findByText('这张资金单的状态刚变了（可能被别人处理过），请刷新后再看', {}, LONG)).toBeInTheDocument();
});
