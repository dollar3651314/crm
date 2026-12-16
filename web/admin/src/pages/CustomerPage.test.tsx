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

/** 运营：全部范围；看客户、打标签、改销售、看 / 改账号归属、改系统参数 */
const OP = { ...ME, name: '运营O1', perms: ['KH-01', 'KH-02', 'KH-11', 'XS-04', 'XS-07', 'IB-01', 'IB-02', 'XT-03'], dataScope: 'ALL' };
/** 销售：只看名下，能写跟进 */
const SL = { ...ME, name: '销售张三', perms: ['KH-01', 'XS-02'], dataScope: 'OWN' };

const row = (id: number, over: object = {}) => ({
  id,
  customerNo: `KH-20261209-${String(id).padStart(4, '0')}`,
  email: 'ri***@example.test',
  name: `客户${id}`,
  countryCode: 'MY',
  status: 'ACTIVE',
  salesId: 31,
  salesName: '张三',
  parentIbId: 5,
  parentIbName: '林代理',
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
const LIST = '/api/admin/customers?size=10';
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
    [LIST]: () => json(page([row(1), row(2, { salesId: null, salesName: null, parentIbId: null, parentIbName: null, kycVerifiedAt: null, refSource: 'NATURAL', status: 'REGISTERED' })])),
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
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [1, 2], salesId: 32, reason: '' }]);
});

test('AC-35-05 客户列表选每页 50、筛状态，去别的页再回来还在；退出登录（清掉记住的筛选）后恢复默认每页 10、不筛', async () => {
  const f = loggedIn({
    [LIST]: () => json(page([row(1)])),
    '/api/admin/customers?size=50': () => json(page([row(1)])),
    '/api/admin/customers?size=50&status=ACTIVE': () => json(page([row(5)])),
    [TAGS]: tags,
    [SALES]: sales,
    '/api/admin/home/todos': () => json({ items: [] }),
  }, OP);
  const first = renderAt('/customers');
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '每页条数' }));
  await user.click(await screen.findByTitle('50 条/页', {}, LONG));
  await waitFor(() => expect(calls(f)).toContain('/api/admin/customers?size=50'), LONG);
  await user.click(screen.getByRole('combobox', { name: '状态' }));
  await user.click(await screen.findByTitle('正常', {}, LONG));
  await screen.findByText('客户5', {}, LONG);
  first.unmount();
  f.mockClear();
  // 回来（同一次浏览器会话）：直接按记住的每页 50 + 状态取
  const again = renderAt('/customers');
  await screen.findByText('客户5', {}, LONG);
  expect(calls(f).filter((u) => u.startsWith('/api/admin/customers?'))).toEqual(['/api/admin/customers?size=50&status=ACTIVE']);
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
    '/api/admin/ib/accounts/5100231/owner': () => json({ owner: { login: 5100231, ibId: 6, ibName: '周代理' } }),
  }, { ...OP, perms: ['KH-01', 'KH-11', 'IB-01'] });
  renderAt('/customers/7');
  const ov = await screen.findByTestId('cust-overview', {}, LONG);
  expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('客户 / 客户7 · 客户档案');
  expect(within(ov).getByTestId('cust-parent')).toHaveTextContent('林代理 IB 5');
  expect(within(ov).getByTestId('cust-sales')).toHaveTextContent('张三');
  expect(ov).toHaveTextContent('推广链接 · IB1A2B3C4D');
  expect(ov).toHaveTextContent('已认证 2026-12-09 12:00:00');
  expect(within(ov).getByTestId('cust-email')).toHaveTextContent('ri***@example.test');
  expect(ov).toHaveTextContent('邮箱已打码');
  expect(within(screen.getByTestId('cust-tags')).getByText('重点客户')).toBeInTheDocument();
  expect(await screen.findByTestId('owner-5100231', {}, LONG)).toHaveTextContent('周代理 IB 6');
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
  expect(bodyOf(f, '/api/admin/customers/assign')).toEqual([{ customerIds: [7], salesId: 32, reason: '客户要求换人' }]);

  await user.click(screen.getByRole('combobox', { name: '标签' }));
  await user.click(await screen.findByTitle('VIP 意向', {}, LONG));
  await user.click(screen.getByTestId('tag-add'));
  await waitFor(() => expect(bodyOf(f, '/api/admin/customers/7/tags')).toEqual([{ tagIds: [2] }]), LONG);
  await user.click(screen.getByTestId('cust-tag').querySelector('.ant-tag-close-icon') as HTMLElement);
  await waitFor(() => expect(f.mock.calls.some(([u, i]) => u === '/api/admin/customers/7/tags/1' && (i as RequestInit).method === 'DELETE')).toBe(true), LONG);

  await user.click(screen.getByTestId('owner-move-5100231'));
  dialog = await screen.findByRole('dialog', {}, LONG);
  await user.type(within(dialog).getByLabelText('新上级的 IB 编号'), '6');
  await user.type(within(dialog).getByLabelText('原因（必填，写进审计）'), '客户要求');
  await user.click(within(dialog).getByRole('checkbox'));
  await user.click(within(dialog).getByRole('button', { name: '提交审批' }));
  expect(await screen.findByText('已提交审批：交易账号 5100231 改上级，批准后生效', {}, LONG)).toBeInTheDocument();
  expect(bodyOf(f, '/api/admin/ib/accounts/5100231/owner')).toEqual([{ ibId: 6, reason: '客户要求' }]);
});

test('客户档案（这位客户是 IB）：列出归属这位 IB 的账号、系统默认上级是不是它；XT-03 设为默认上级发客户号', async () => {
  let dp = { customerId: '', customerNo: '', name: '' };
  const f = loggedIn({
    '/api/admin/customers/7': () => json({ ...DETAIL, ibId: 5 }),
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
  expect(within(ib).getByRole('heading', { level: 2 })).toHaveTextContent('这位客户是 IB（编号 5）');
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
