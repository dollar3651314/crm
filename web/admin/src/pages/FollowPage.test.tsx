import { render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../Providers';
import { App } from '../App';
import i18n from '../i18n';
import { ME, bodyOf, json, loggedIn } from '../testsupport/api';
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

const SL = { ...ME, name: '销售李四', perms: ['KH-01', 'XS-02'], dataScope: 'OWN' };
const row = (id: number, over: object = {}) => ({
  id, customerNo: `KH-20261209-000${id}`, email: 'x***@example.test', name: `客户${id}`, countryCode: 'VN', status: 'ACTIVE', salesId: 7, salesName: '销售李四',
  parentIbId: null, parentIbName: null, tags: [], createdAt: '2026-12-09T08:00', refSource: 'NATURAL', kycVerifiedAt: null, lastLoginAt: null,
  lastFollowUp: null, lastFollowUpAt: null, ...over,
});
const page = (items: object[], over: object = {}) => ({ items, total: items.length, size: 10, next: null, stats: { verified: 0 }, ...over });
const LIST = '/api/admin/customers?size=10';

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('销售跟进页：要 XS-02；只看名下的标题"我的跟进"、写数据范围；每行最近一次跟进和时间，没有的写"还没跟进"', async () => {
  loggedIn({}, { ...ME, perms: ['KH-01'] });
  const { unmount } = renderAt('/follow');
  expect(await screen.findByText('没有权限', {}, LONG)).toBeInTheDocument();
  unmount();
  loggedIn({ [LIST]: () => json(page([row(1, { lastFollowUp: '已电话，周五再联系', lastFollowUpAt: '2026-12-10T09:00:00' }), row(2)], { total: 2 })) }, SL);
  renderAt('/follow');
  expect(await screen.findByRole('heading', { name: '我的跟进' }, LONG)).toBeInTheDocument();
  const table = await screen.findByRole('table', {}, LONG);
  await within(table).findByText('客户2', {}, LONG);
  expect(screen.getByTestId('scope-hint')).toHaveTextContent('数据范围：名下');
  expect(screen.getByTestId('kpi-total')).toHaveTextContent('客户2');
  const r1 = within(table).getByText('客户1').closest('tr') as HTMLElement;
  expect(r1).toHaveTextContent('已电话，周五再联系');
  expect(r1).toHaveTextContent('2026-12-10 09:00:00');
  expect(within(table).getByText('客户2').closest('tr')).toHaveTextContent('还没跟进');
});

test('销售跟进：筛"还没跟进"发 hasFollowUp=false；每行"写跟进"保存后提示、重取列表', async () => {
  let n = 0;
  const f = loggedIn({
    [LIST]: () => json(page([row(1)])),
    [`${LIST}&hasFollowUp=false`]: () => json(n++ === 0 ? page([row(2)]) : page([])),
    '/api/admin/customers/2/follow-ups': () => json({ ok: true }),
  }, SL);
  renderAt('/follow');
  await screen.findByText('客户1', {}, LONG);
  const user = setupUser();
  await user.click(screen.getByRole('combobox', { name: '跟进' }));
  await user.click(await screen.findByTitle('还没跟进', {}, LONG));
  await screen.findByText('客户2', {}, LONG);
  await user.click(screen.getByTestId('fu-write-2'));
  const dialog = await screen.findByRole('dialog', {}, LONG);
  expect(dialog).toHaveTextContent('写跟进 · 客户2');
  await user.type(within(dialog).getByLabelText('跟进内容'), '首次电话，客户在考虑');
  await user.click(within(dialog).getByRole('button', { name: '保存跟进' }));
  expect(await screen.findByTestId('done', {}, LONG)).toHaveTextContent('跟进已保存');
  expect(bodyOf(f, '/api/admin/customers/2/follow-ups')).toEqual([{ content: '首次电话，客户在考虑' }]);
  await waitFor(() => expect(screen.getByTestId('empty-filtered')).toBeInTheDocument(), LONG);
});
