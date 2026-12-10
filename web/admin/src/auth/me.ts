import { createContext, useContext } from 'react';

export interface Me {
  staffId: number;
  name: string;
  superAdmin: boolean;
  testAdmin: boolean;
  /** 权限点（说明书 31）：菜单、按钮按它显示（R-31-01）；超管是全部 */
  perms?: string[];
}

/** 有没有这个权限点 */
export const can = (me: Me | null, perm: string) => !!me?.perms?.includes(perm);

export const MeContext = createContext<Me | null>(null);
export const useMe = () => useContext(MeContext);

/** 登录后回到哪：只认站内路径（以 / 开头、不是 //），别的一律回首页，防止被拿来跳到外站 */
export function safeBack(back: string | null): string {
  if (!back || !back.startsWith('/') || back.startsWith('//') || back.startsWith('/\\') || back.startsWith('/login')) return '/home';
  return back;
}
