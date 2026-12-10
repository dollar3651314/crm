// 后台名字按当前语言取（PR #10 产品 🟢5）：中文界面用 names.admin，英文界面用 names.adminEn。名字只在 web/names.json 写一次。
import names from '../../../names.json';

export function adminName(lang: string | undefined): string {
  return lang && lang.toLowerCase().startsWith('en') ? names.adminEn : names.admin;
}
