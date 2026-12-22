import { render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { Providers } from './Providers';
import { App } from './App';
import i18n from './i18n';
import { MENU_ITEMS } from './config/menu';
import list from './config/presetRoles.json';
import { loggedIn } from './testsupport/api';

// 第 6 批 B6-8 口径总核 AC-31-01 前端半：7 个预置角色逐个登录，左侧菜单和说明书 31 第 2 节一致（清单 config/presetRoles.json，
// 后端 PresetRolesTest 用同一份核 /api/admin/me）；菜单里没有的页，直接输网址显示"没有权限"（R-31-01）。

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
});
afterEach(() => {
  vi.unstubAllGlobals();
});

const ALL = [...list.all, ...list.void];

/**
 * 直接输网址进菜单里没有的页，现在还不显示"没有权限"的（B6-8 核出来的口径缺口，不挡 AC-31-01 的菜单核对，进《待统一修复清单》，不在本块改别块的页）：
 * 资金管理、返佣方案、风控限制三页自己没判权限点（别的页都在页里渲染 NoPermission）；MT5 是有意的（第 2 批收尾 #46：客服、财务从首页待办进 /mt5 的核对标签，按 SP-01 / SP-03 判）。
 * 修好一页就从这里删掉那一项——下面的用例要求这里列的页"确实还没显示没有权限"，列多了会红。
 */
const KNOWN_GAPS: Record<string, string[]> = {
  cs: ['funds', 'mt5', 'plans', 'risk'],
  op: ['funds', 'risk'],
  fn: ['mt5', 'plans'],
  rk: ['plans'],
  sl: ['funds', 'plans', 'risk'],
  slm: ['funds', 'plans', 'risk'],
};

test('清单本身：7 个预置角色，菜单里的页都在 menu.ts 里，超管看到全部菜单', () => {
  expect(list.roles.map((r) => r.code)).toEqual(['sa', 'cs', 'op', 'fn', 'rk', 'sl', 'slm']);
  const keys = MENU_ITEMS.map((m) => m.key);
  for (const r of list.roles) for (const k of r.menu) expect(keys, `${r.code} ${k}`).toContain(k);
  expect(list.roles[0].menu).toEqual(keys);
});

for (const r of list.roles) {
  test(`AC-31-01 ${r.name}（${r.code}）登录：菜单是 ${r.menu.join('、')}；别的页直接输网址显示没有权限（已知缺口除外）`, async () => {
    const perms = r.perms === 'ALL' ? ALL : (r.perms as string[]);
    loggedIn({}, { staffId: 70, name: `B68-${r.code}`, superAdmin: r.code === 'sa', testAdmin: false, perms, dataScope: r.dataScope });
    const home = renderAt('/home');
    const nav = await screen.findByRole('navigation', { name: '主菜单' });
    const shown = within(nav)
      .getAllByRole('link')
      .map((a) => (a.getAttribute('href') ?? '').replace(/^.*\//, ''));
    expect(shown).toEqual(r.menu);
    home.unmount();
    for (const m of MENU_ITEMS.filter((x) => !r.menu.includes(x.key))) {
      const page = renderAt(`/${m.key}`);
      const gap = (KNOWN_GAPS[r.code] ?? []).includes(m.key);
      if (gap) {
        await screen.findAllByRole('navigation', { name: '主菜单' });
        expect(screen.queryByText('没有权限'), `${r.code} /${m.key} 已经显示没有权限了，从 KNOWN_GAPS 删掉`).toBeNull();
      } else {
        await expect(screen.findByText('没有权限'), `${r.code} 直接进 /${m.key}`).resolves.toBeInTheDocument();
      }
      page.unmount();
    }
  });
}
