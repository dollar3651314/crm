// 界面不露内部编号（crm-regression-fix-b 🟡15：IB 页"O2 审批"、设置页"安全提醒（N13）"、日报页脚"FL-Q21 Amos 12-08"）。
// 扫两边界面文案（web/admin、web/portal 的 i18n/zh-CN.json、en.json 的值）和资金单系统说明的英文（web/sysText.json 的 en）：
//   不许出现评审 / 清单编号（FL-Q21、O2、N13、E-51、TG-1、R7、Z3、AC-05-80、R-11-12、C145 这类）和人名 Amos；
//   权限点编号（两个大写字母 - 两位数字，如 ZJ-01、XT-05）是员工在角色页看得到的东西，照常写；MT5、TRC20 这类行业名词也照常写（ALLOW）。
// 另扫后端 crm-app/src/main/java 里像句子的字符串字面量（带中文或空格）：告警邮件、资金单说明、权限点名称、报错提示都从这里出（crm-regression-fix-b 🟡15 第 2 处：
//   安全提醒邮件"TG-1 前人工核对后退回出金"、管理员单人完成提醒"按 Amos 12-23 的决定"）；注释行、注解行（@DisplayName 等）、日志行（log. / LOG.）、程序内部错误（new IllegalStateException，只进日志、给用户的是 500）不算。
// **拦不了（只能靠审查；#272 复审 🟡2）**：
//   - 编号单独成一个字符串再拼进句子（"安全提醒（" + "N13" + "）"）："N13" 这一段不带中文、不带空格，不当句子扫；
//   - 整行带 log. / LOG. / logger. 或 new IllegalStateException( 的行整行跳过，同一行里别的给人看的字符串也一起漏了；
//   - 不在双引号里的文字（Java 文本块 """…"""、字符常量）、前端 .tsx 里直接写的中文（不经 i18n 的）。
// 读 JSON 用 JSON.parse；正则只用来在文案里认编号的样子（见 check-checks.mjs 的 HAND_SCAN）。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const FILES = ['web/admin/src/i18n/zh-CN.json', 'web/admin/src/i18n/en.json', 'web/portal/src/i18n/zh-CN.json', 'web/portal/src/i18n/en.json'];
/** 长得像编号、其实是行业名词的 */
export const ALLOW = new Set(['MT5', 'MT4', 'TRC20', 'ERC20', 'BEP20', 'BSC20', 'H5', 'A4', 'B2B', 'B2C', 'P2P', 'AES-256', 'SHA-256']);
/** 权限点：两个大写字母 - 两位数字 */
const PERM = /^[A-Z]{2}-\d{2}$/;
/** 单号、客户号例子：字母 - 6 或 8 位日期 - 序号（WDR-261208-000001、TRF-261208-000005、KH-20261209-0001；#272 审查 🟡2），是给用户看的号，不是内部编号 */
const DOC_NO = /^[A-Z]{1,4}-\d{6}(?:\d{2})?-\d+$/;
/** 内部编号的样子（整个词都要像）：FL-Q21、S-Q32；E-51、TG-1、AC-05-80、R-11-12；O2、N13、R7、C145；B6-11a、D4-1 */
export const SHAPES = [/^[A-Z]{1,2}-Q\d+$/, /^[A-Z]{1,3}-\d+(?:-\d+)*[a-z]?$/, /^[A-Z]\d{1,3}$/, /^[A-Z]\d{1,2}-\d+[a-z]?$/, /^Amos$/];

/** 一句文案里的内部编号（去掉 {{变量}}，按字母、数字、连字符切词再看）；客户号例子（C8M3 QZ7K D2X6、C000001）不像编号，不算 */
export function codesIn(text) {
  const s = String(text).replace(/\{\{[^}]*\}\}/g, ' ');
  const out = [];
  for (const raw of s.split(/[^A-Za-z0-9-]+/)) {
    const tok = raw.replace(/^-+|-+$/g, '');
    if (!tok || ALLOW.has(tok) || PERM.test(tok) || DOC_NO.test(tok)) continue;
    if (SHAPES.some((r) => r.test(tok))) out.push(tok);
  }
  return out;
}

function walk(o, path, out) {
  if (typeof o === 'string') out.push([path, o]);
  else if (Array.isArray(o)) o.forEach((v, i) => walk(v, `${path}[${i}]`, out));
  else if (o && typeof o === 'object') for (const [k, v] of Object.entries(o)) walk(v, path ? `${path}.${k}` : k, out);
  return out;
}

/** files：{ 路径: JSON 文本 }；sysText：web/sysText.json 的文本（可没有） */
export function problems(files, sysText) {
  const p = [];
  for (const [f, text] of Object.entries(files)) {
    for (const [k, v] of walk(JSON.parse(text), '', [])) {
      const c = codesIn(v);
      if (c.length) p.push(`${f} 的 ${k}：界面文案里有内部编号 ${[...new Set(c)].join('、')}（"${v.slice(0, 60)}"）`);
    }
  }
  if (sysText) {
    const t = JSON.parse(sysText);
    for (const [i, r] of [...(t.rules ?? []), ...(t.summaryRules ?? [])].entries()) {
      const c = codesIn(r.en ?? '');
      if (c.length) p.push(`web/sysText.json 第 ${i + 1} 条规则的英文：有内部编号 ${[...new Set(c)].join('、')}`);
    }
  }
  return p;
}

const LITERAL = /"((?:[^"\\]|\\.)*)"/g;
const SENTENCE = /[\u4e00-\u9fff ]/;
/** 后端源码：{ 路径: Java 文本 } → 像句子的字符串字面量里的内部编号 */
export function javaProblems(files) {
  const p = [];
  for (const [f, text] of Object.entries(files)) {
    text.split('\n').forEach((line, i) => {
      const t = line.trim();
      if (/^(\*|\/\/|\/\*|@)/.test(t) || /\b(log|LOG|logger)\.\w+\(/.test(t) || t.includes('new IllegalStateException(')) return;
      for (const m of t.matchAll(LITERAL)) {
        if (!SENTENCE.test(m[1])) continue;
        const c = codesIn(m[1]);
        if (c.length) p.push(`${f} 第 ${i + 1} 行：给人看的文字里有内部编号 ${[...new Set(c)].join('、')}（"${m[1].slice(0, 60)}"）`);
      }
    });
  }
  return p;
}

function javaFiles(dir, root, out = {}) {
  for (const n of readdirSync(dir)) {
    const f = join(dir, n);
    if (statSync(f).isDirectory()) javaFiles(f, root, out);
    else if (n.endsWith('.java')) out[relative(root, f)] = readFileSync(f, 'utf8');
  }
  return out;
}

export function checkRepo(root = ROOT) {
  const files = Object.fromEntries(FILES.map((f) => [f, readFileSync(resolve(root, f), 'utf8')]));
  return [...problems(files, readFileSync(resolve(root, 'web/sysText.json'), 'utf8')),
    ...javaProblems(javaFiles(resolve(root, 'crm-app/src/main/java'), root))];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const p = checkRepo();
  if (p.length) {
    console.error(`界面文案里有内部编号，${p.length} 处（评审 / 清单编号、人名不给用户看；权限点 ZJ-01 这类照常写）：\n- ${p.join('\n- ')}`);
    process.exit(1);
  }
  console.log('界面文案里没有内部编号');
}
