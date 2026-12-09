import { render, screen } from '@testing-library/react';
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

test('外壳能渲染，标题用统一的名字', () => {
  expect(names.portal).toBe('外部门户');
  renderApp();
  expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(names.portal);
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
