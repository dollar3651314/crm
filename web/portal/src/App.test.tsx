import { act, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Providers } from './Providers';
import { App } from './App';
import i18n from './i18n';
import names from '../../names.json';

function renderApp() {
  return render(
    <Providers>
      <App />
    </Providers>,
  );
}

beforeEach(async () => {
  await i18n.changeLanguage('zh-CN');
});

test('外壳能渲染，客户看到的是经纪商品牌，不是内部叫法"外部门户"', () => {
  expect(names.portal).toBe('外部门户');
  renderApp();
  expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(names.portalBrand);
  expect(screen.getByRole('banner')).toHaveTextContent(names.portalBrand);
  expect(document.body).not.toHaveTextContent(names.portal);
  expect(screen.getByText('门户页面还没做')).toBeInTheDocument();
});

test('中英切换框架：点按钮切英文、再切回中文，选择记在浏览器里', async () => {
  renderApp();
  await userEvent.click(screen.getByRole('button', { name: '切换到英文' }));
  expect(await screen.findByText('Portal pages are not built yet')).toBeInTheDocument();
  expect(localStorage.getItem('crm-portal-lang')).toBe('en');
  await userEvent.click(screen.getByRole('button', { name: 'Switch to Chinese' }));
  expect(await screen.findByText('门户页面还没做')).toBeInTheDocument();
  expect(localStorage.getItem('crm-portal-lang')).toBe('zh-CN');
});

test('中英两份翻译的键一样（漏翻会拦）', async () => {
  const zh = (await import('./i18n/zh-CN.json')).default;
  const en = (await import('./i18n/en.json')).default;
  const keys = (o: object, p = ''): string[] =>
    Object.entries(o).flatMap(([k, v]) => (typeof v === 'object' ? keys(v as object, `${p}${k}.`) : [`${p}${k}`]));
  expect(keys(en).sort()).toEqual(keys(zh).sort());
});

test('顶栏：EN 按钮左边的"服务器时间 GMT+2"，偏移取自后端；格式不对就不显示（Amos 2026-12-09 定）', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify({ serverOffsetHours: 2 }))));
  const { unmount } = renderApp();
  const tag = await screen.findByTestId('server-tz');
  expect(tag).toHaveTextContent('服务器时间 GMT+2');
  const btn = screen.getByRole('button', { name: '切换到英文' });
  expect(tag.compareDocumentPosition(btn) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  unmount();
  const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response(JSON.stringify({ serverOffsetHours: '2' }))));
  renderApp();
  await act(async () => {});
  expect(screen.queryByTestId('server-tz')).toBeNull();
  warn.mockRestore();
  vi.unstubAllGlobals();
});
