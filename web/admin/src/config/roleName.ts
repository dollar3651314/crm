// 预置角色名在英文界面显示英文（crm-regression-fix-b#1 第 17 项：英文模式角色名还是"超管""财务"）。
// 角色名存在库里（V2 迁移插的中文名，员工可以改）；只有预置角色、名字还是当初那个中文名时才换成英文，改过名的、自建的原样显示。
import i18n from '../i18n';

export const PRESET_ZH: Record<string, string> = { sa: '超管', cs: '客服', op: '运营', fn: '财务', rk: '风控', sl: '销售', slm: '销售主管' };
export const PRESET_EN: Record<string, string> = { sa: 'Super admin', cs: 'Customer service', op: 'Operations', fn: 'Finance', rk: 'Risk', sl: 'Sales', slm: 'Sales manager' };

export function roleLabel(code: string | null | undefined, name: string, lang: string = i18n.language): string {
  if (!code || !lang.toLowerCase().startsWith('en')) return name;
  return PRESET_ZH[code] === name ? PRESET_EN[code] : name;
}
