/**
 * 内部后台的菜单：分组和顺序取自原型 v6（MENU）。key 也是路由路径（/admin/<key>）。
 * batch = 这一页在开发计划里第几批做；还没做的页显示占位页（PlaceholderPage）。
 * perms = 看这一页要的权限点（说明书 31），有其中一个就能看；没有的不显示（R-31-01），直接输网址进来显示"无权限"（占位页也一样）。
 * 不写 = 人人都有（只有首页）。对应关系照原型 v6 的 PAGEP（审批中心 = 任一审核权限，这里用 SP-01"审批中心查看"），
 * 设置页：原型是人人都有，但 AC-14-01 要"只有 ZJ-01 的员工只看到首页和资金管理"，所以按 XT-02～XT-08 任一个（第 1 批 D1，偏离原型，已在 PR 里单列）。
 */
export interface MenuItem {
  key: string;
  batch: number;
  perms?: readonly string[];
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
  audit: 'FileSearchOutlined',
};

export interface MenuGroup {
  key: string;
  items: MenuItem[];
}

export const MENU: MenuGroup[] = [
  { key: 'work', items: [{ key: 'home', batch: 1 }, { key: 'approvals', batch: 1, perms: ['SP-01'] }] },
  { key: 'customer', items: [{ key: 'customers', batch: 2, perms: ['KH-01'] }] },
  { key: 'funds', items: [{ key: 'funds', batch: 3, perms: ['ZJ-01'] }, { key: 'report', batch: 3, perms: ['ZJ-02'] }] },
  {
    key: 'rebate',
    items: [
      { key: 'ibtree', batch: 5, perms: ['IB-01'] },
      { key: 'plans', batch: 5, perms: ['FY-01', 'FY-02', 'FY-03', 'FY-04'] },
      { key: 'commission', batch: 5, perms: ['FY-05'] },
      // IB 申请：只认 SP-08（IB 申请审核）。KH-14（发起升级）不给看：会让销售看到全部 IB 申请，数据范围没定义（PR #12 产品审查 🟡4，产品在说明书 31 补）
      { key: 'ibapps', batch: 5, perms: ['SP-08'] },
      // MT5：只给 MT-01（原型；第 2 批收尾 #46 偏离第 1 条改回）。客服不显示这个菜单，待人工核对的开户单、改杠杆单从首页待办直接进
      // /mt5/open、/mt5/leverage（标签按 SP-01 / SP-03 判；原型放在审批中心，要新审批类型 = 要迁移，先保留）
      { key: 'mt5', batch: 2, perms: ['MT-01'] },
    ],
  },
  {
    key: 'sales',
    items: [
      { key: 'assign', batch: 2, perms: ['XS-04', 'XS-05', 'XS-06', 'XS-07'] },
      { key: 'follow', batch: 2, perms: ['XS-02'] },
      { key: 'perf', batch: 5, perms: ['XS-01'] },
    ],
  },
  { key: 'risk', items: [{ key: 'risk', batch: 4, perms: ['FK-01', 'FK-02', 'FY-06'] }] },
  {
    key: 'system',
    items: [
      { key: 'staff', batch: 1, perms: ['XT-01'] },
      { key: 'settings', batch: 1, perms: ['XT-02', 'XT-03', 'XT-04', 'XT-05', 'XT-06', 'XT-07', 'XT-08'] },
      // 审计日志：XT-08（说明书 33 的 SJ-6；第 1 批 D3a）
      { key: 'audit', batch: 1, perms: ['XT-08'] },
    ],
  },
];

export const MENU_ITEMS: MenuItem[] = MENU.flatMap((g) => g.items);

/** 这个员工能不能看这一页（有其中一个权限点；不写权限点的人人能看） */
export function canSee(me: { perms?: string[] } | null, m: MenuItem): boolean {
  const perms = new Set(me?.perms ?? []);
  return !m.perms || m.perms.some((p) => perms.has(p));
}

/** 按当前员工的权限点过滤菜单（没有的不显示；分组里一项都不剩的整组不显示） */
export function visibleMenu(me: { perms?: string[] } | null): MenuGroup[] {
  return MENU.map((g) => ({ ...g, items: g.items.filter((m) => canSee(me, m)) })).filter((g) => g.items.length > 0);
}
