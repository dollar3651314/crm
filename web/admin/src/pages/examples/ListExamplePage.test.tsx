import { StrictMode } from 'react';
import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from '../../Providers';
import { App } from '../../App';
import i18n from '../../i18n';
import { ME, loggedIn } from '../../testsupport/api';
import { LONG, setupUser } from '../../testsupport/user';
import { clearListState } from '../../listState';
import { exampleRows, fakeFetch } from './ListExamplePage';

// 示例页 /admin/_examples/list（第 1 批 D4-2）：vitest 是 test 模式，路由在；每个演示状态都出得来。生产构建里没有它见 examplesBuild.test.ts。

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

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
  clearListState();
});
afterEach(() => vi.unstubAllGlobals());

test('假接口按 (时间, 编号) 游标翻页：57 行每页 10 条翻 6 页，不重不漏（含同一秒注册的两行）', () => {
  const rows = exampleRows();
  const seen: string[] = [];
  let after: string | null = null;
  for (let i = 0; i < 10; i++) {
    const p = fakeFetch(rows, `x?size=10&sort=desc&span=all${after ? `&after=${after}` : ''}`);
    seen.push(...p.items.map((r) => r.id));
    after = p.next;
    if (!after) break;
  }
  expect(seen).toHaveLength(57);
  expect(new Set(seen).size).toBe(57);
  // 同一秒的两行按编号倒序挨着
  expect(rows[4].at).toBe(rows[5].at);
  expect(seen.indexOf('C10005')).toBe(seen.indexOf('C10006') - 1);
});

test('示例页 正常：数据范围提示、统计卡、10 行、长串、批量勾选框；状态切换有 5 种', async () => {
  loggedIn({}, { ...ME, dataScope: 'OWN' });
  renderAt('/_examples/list');
  expect(await screen.findByTestId('scope-hint', {}, LONG)).toHaveTextContent('数据范围：名下 · 列表和统计只算你能看的');
  await screen.findByText('C10001', {}, LONG);
  expect(screen.getByRole('table').querySelectorAll('tbody tr.ant-table-row')).toHaveLength(10);
  expect(screen.getByText('WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces0')).toBeInTheDocument();
  expect(screen.getByTestId('kpi-total')).toHaveTextContent('客户数');
  expect(screen.getByTestId('pager-total')).toHaveTextContent(/^共 \d+ 条 · 第 1 \/ \d+ 页$/);
  expect(screen.getAllByTestId('scope-cell').length).toBe(10);
  expect(screen.getByTestId('ex-state').querySelectorAll('.ant-segmented-item')).toHaveLength(5);
  await setupUser().click(screen.getByTestId('pager-next'));
  expect(await screen.findByText('C10011', {}, LONG)).toBeInTheDocument();
  expect(screen.getByTestId('pager-total')).toHaveTextContent(/第 2 \/ \d+ 页/);
});

test('示例页 还没有数据：说明 + 去做的按钮；筛选后没结果：清除筛选', async () => {
  loggedIn({}, { ...ME, dataScope: 'OWN' });
  const r = renderAt('/_examples/list?state=empty');
  expect(await screen.findByTestId('empty-never', {}, LONG)).toHaveTextContent('还没有客户客户在门户注册后会出现在这里。只显示所选时间段里的记录（见上方日期），更早的可在“日期范围”里选更长的时间去看注册链接');
  r.unmount();
  renderAt('/_examples/list?state=filtered');
  expect(await screen.findByTestId('empty-filtered', {}, LONG)).toHaveTextContent('没有符合筛选条件的结果');
  await setupUser().click(screen.getByTestId('clear-filters'));
  expect(await screen.findByText('C10001', {}, LONG)).toBeInTheDocument();
});

test('示例页 加载中是骨架屏；出错有"重试"，点了恢复', async () => {
  loggedIn({}, { ...ME, dataScope: 'OWN' });
  const r = renderAt('/_examples/list?state=loading');
  expect(await screen.findByTestId('list-skeleton', {}, LONG)).toBeInTheDocument();
  r.unmount();
  renderAt('/_examples/list?state=error');
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('出错了，请稍后再试');
  await setupUser().click(screen.getByTestId('retry'));
  expect(await screen.findByText('C10001', {}, LONG)).toBeInTheDocument();
});

test('示例页 出错在开发模式（StrictMode 取数跑两次）也看得到：点"重试"之前一直出错，点了才恢复（PR #27 联合审查 🟢1）', async () => {
  loggedIn({}, { ...ME, dataScope: 'OWN' });
  render(
    <StrictMode>
      <MemoryRouter initialEntries={['/_examples/list?state=error']}>
        <Providers>
          <App />
        </Providers>
      </MemoryRouter>
    </StrictMode>,
  );
  expect(await screen.findByTestId('error', {}, LONG)).toHaveTextContent('出错了，请稍后再试');
  // 两次取数都回来以后还是出错、没有数据
  await new Promise((ok) => setTimeout(ok, 400));
  expect(screen.getByTestId('error')).toBeInTheDocument();
  expect(screen.queryByText('C10001')).toBeNull();
  // 点错误框里的文字不算重试：还是出错（PR #27 第 3 轮复审 🟢D）
  const user = setupUser();
  await user.click(screen.getByText('出错了，请稍后再试', { exact: true }));
  // 再用别的方式重取一次（搜索）：没点过"重试"，照样出错
  await user.type(screen.getByPlaceholderText('搜客户号、姓名', { exact: true }), 'C1{Enter}');
  await new Promise((ok) => setTimeout(ok, 400));
  expect(screen.getByTestId('error')).toBeInTheDocument();
  expect(screen.queryByText('C10001')).toBeNull();
  await user.click(screen.getByTestId('retry'));
  expect(await screen.findByText('C10001', {}, LONG)).toBeInTheDocument();
});

test('示例页 英文', async () => {
  await i18n.changeLanguage('en');
  loggedIn({}, { ...ME, dataScope: 'ALL' });
  renderAt('/_examples/list');
  expect(await screen.findByRole('heading', { name: 'List component example' }, LONG)).toBeInTheDocument();
  expect(await screen.findByTestId('scope-hint', {}, LONG)).toHaveTextContent('Data scope: All · lists and totals only count what you can see');
});
