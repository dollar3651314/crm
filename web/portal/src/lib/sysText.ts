// 资金单的系统说明（后端写死的中文，例如"调账审批通过"）在英文界面翻成英文（crm-regression-fix-b#1 第 3 项）。
// 规则只在 web/sysText.json 写一次（两个前端共用）；新增系统说明漏了规则，scripts/check-sys-text.mjs 在 CI 里拦。
// 中文界面、没有规则的（员工手写的原因）原样返回。
import table from '../../../sysText.json';

const RULES = table.rules.map((r) => ({ re: new RegExp(r.zh), en: r.en }));

export function sysText(s: string | null | undefined, lang: string | undefined): string {
  if (!s) return '';
  if (!lang || !lang.toLowerCase().startsWith('en')) return s;
  for (const r of RULES) {
    const m = r.re.exec(s);
    if (m) return r.en.replace(/\$(\d)/g, (_, n: string) => m[Number(n)] ?? '');
  }
  return s;
}
