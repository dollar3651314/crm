import { createContext, useContext } from 'react';

export interface Me {
  staffId: number;
  name: string;
  superAdmin: boolean;
  testAdmin: boolean;
  /** 权限点（说明书 31）：菜单、按钮按它显示（R-31-01）；超管是全部 */
  perms?: string[];
  /** 本人角色上的数据范围（第 1 批 D4-1 后端给；列表上方"数据范围：名下"那行提示用，DataList 的 scoped） */
  dataScope?: 'ALL' | 'TEAM' | 'OWN';
  /** 显不显示"模拟邮箱（仅测试环境）"菜单（crm-sim-mailbox#1）：后端只在非生产 + 超管时给 true；生产没有这个页 */
  simMailbox?: boolean;
  /** 显不显示"模拟入金 / 交易（仅测试环境）"菜单（crm-sim-console#1）：同上，后端只在非生产 + 超管时给 true */
  simConsole?: boolean;
  /** 当前跑的版本（提交号前 8 位，crm-regression-fix-b）：只给超管；本机构建没有提交号时为 null */
  version?: string | null;
}

/** 有没有这个权限点 */
export const can = (me: Me | null, perm: string) => !!me?.perms?.includes(perm);

export const MeContext = createContext<Me | null>(null);
export const useMe = () => useContext(MeContext);

/** "权限已变更"提示（R-14-08）：登录门禁收到事件后置上，外壳顶部显示，点"知道了"收起 */
export interface PermNotice {
  changed: boolean;
  dismiss: () => void;
}
export const PermNoticeContext = createContext<PermNotice>({ changed: false, dismiss: () => {} });
export const usePermNotice = () => useContext(PermNoticeContext);

/** 登录后回到哪：只认站内路径（以 / 开头、不是 //），别的一律回首页，防止被拿来跳到外站 */
export function safeBack(back: string | null): string {
  if (!back || !back.startsWith('/') || back.startsWith('//') || back.startsWith('/\\') || back.startsWith('/login')) return '/home';
  return back;
}
