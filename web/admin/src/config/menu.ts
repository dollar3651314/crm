/**
 * 内部后台的菜单：分组和顺序取自原型 v6（MENU）。key 也是路由路径（/admin/<key>）。
 * batch = 这一页在开发计划里第几批做；还没做的页显示占位页（PlaceholderPage）。
 * perm = 看这一页要的权限点（说明书 31）：没有的不显示（R-31-01）。还没做的页先不写 perm（照样显示占位页），做到那一批时补上。
 */
export interface MenuItem {
  key: string;
  batch: number;
  perm?: string;
}

/** 菜单图标：意思对上原型 v6 的 ICON_OF（home、approvals、users、wallet、report、tree……），用 @ant-design/icons 里相近的（PR #6 产品 🟡3） */
export const ICON_OF: Record<string, string> = {
  home: 'HomeOutlined',
  approvals: 'AuditOutlined',
  customers: 'TeamOutlined',
  funds: 'WalletOutlined',
  report: 'FileTextOutlined',
  ibtree: 'ApartmentOutlined',
  plans: 'ProfileOutlined',
  commission: 'DollarOutlined',
  ibapps: 'SolutionOutlined',
  mt5: 'DatabaseOutlined',
  assign: 'UserSwitchOutlined',
  follow: 'PhoneOutlined',
  perf: 'LineChartOutlined',
  risk: 'SafetyOutlined',
  staff: 'IdcardOutlined',
  settings: 'SettingOutlined',
};

export interface MenuGroup {
  key: string;
  items: MenuItem[];
}

export const MENU: MenuGroup[] = [
  { key: 'work', items: [{ key: 'home', batch: 1 }, { key: 'approvals', batch: 1 }] },
  { key: 'customer', items: [{ key: 'customers', batch: 2 }] },
  { key: 'funds', items: [{ key: 'funds', batch: 3 }, { key: 'report', batch: 3 }] },
  {
    key: 'rebate',
    items: [
      { key: 'ibtree', batch: 5 },
      { key: 'plans', batch: 5 },
      { key: 'commission', batch: 5 },
      { key: 'ibapps', batch: 5 },
      { key: 'mt5', batch: 2 },
    ],
  },
  { key: 'sales', items: [{ key: 'assign', batch: 2 }, { key: 'follow', batch: 2 }, { key: 'perf', batch: 5 }] },
  { key: 'risk', items: [{ key: 'risk', batch: 4 }] },
  { key: 'system', items: [{ key: 'staff', batch: 1, perm: 'XT-01' }, { key: 'settings', batch: 1 }] },
];

export const MENU_ITEMS: MenuItem[] = MENU.flatMap((g) => g.items);

/** 按当前员工的权限点过滤菜单（没有的不显示；分组里一项都不剩的整组不显示） */
export function visibleMenu(me: { perms?: string[] } | null): MenuGroup[] {
  const perms = new Set(me?.perms ?? []);
  return MENU.map((g) => ({ ...g, items: g.items.filter((m) => !m.perm || perms.has(m.perm)) })).filter((g) => g.items.length > 0);
}
