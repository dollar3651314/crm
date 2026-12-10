// 机器检查 M7 的前端一半（C165；PR #18 产品审查 🟡7b：后端支持按对象筛、页面没有入口——PR #17 之后同类第 2 次）。
// 清单 config/adminQueryParams.json 由后端 AdminParamsUsedTest 核对和控制器一字不差；这里核对清单里每个接口的每个查询参数，
// 在"调了这个接口的文件"里真的发出去了，或者登记在 ALLOW 里写明理由。用 TypeScript 编译器的语法树读源码（不用正则读 TS：
// 问题索引《机器检查自己能被绕过》第 6 次的做法），注释天然不算。
//
// "调了这个接口"：文件里有一个字符串 / 模板字面量，内容是这个接口的路径（{id} 这种路径变量对应模板里的 ${…} 或一段字面量），
//   后面紧跟 ?、${…} 或字面量结尾（/api/admin/audit 不会被 /api/admin/audit/options 冒充）。
// "发了"只认这四种写法（都在调这个接口的同一个文件里）：
//   ① xx.set('名字', …) / xx.append('名字', …)；② new URLSearchParams({ 名字: … }) 的键；③ 字符串 / 模板字面量里的 ?名字= 或 &名字=；
//   ④ for (const k of ['名字', …]) { … xx.set(k, …) … }（循环体里真的用 k 去 set）。
// 看不到的：参数在别的文件里 set（共用函数只返回值，调用方自己按名字 set）；发了但值永远是空的；入口藏在永远走不到的条件里——这些靠截图和产品审查。
import ts from 'typescript';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import manifest from './config/adminQueryParams.json';

/** 不用前端发的参数（"接口 参数" → 理由）；每条都要对得上清单 */
const ALLOW: Record<string, string> = {};

/** vitest 在 web/admin 下跑 */
const SRC = join(process.cwd(), 'src');

/** 字面量的文本：模板里的 ${…} 换成 \0（路径变量能对上它，后面紧跟 \0 也算路径结束） */
function literalText(n: ts.Node): string | null {
  if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) return n.text;
  if (ts.isTemplateExpression(n)) return n.head.text + n.templateSpans.map((s) => '\0' + s.literal.text).join('');
  return null;
}

function pathRegex(path: string): RegExp {
  const esc = path.split(/\{[^}]+\}/).map((s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
  return new RegExp(esc.join('(?:\\0|[^/?\\0]+)') + '(?=[?\\0]|$)');
}

const isSetCall = (n: ts.Node): n is ts.CallExpression =>
  ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && ['set', 'append'].includes(n.expression.name.text);

export interface Scan {
  literals: string[];
  sent: Set<string>;
}

/** 一个文件：所有字面量的文本、按四种写法发出去的参数名 */
export function scan(name: string, code: string): Scan {
  const sf = ts.createSourceFile(name, code, ts.ScriptTarget.Latest, true, name.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
  const literals: string[] = [];
  const sent = new Set<string>();
  const visit = (n: ts.Node) => {
    const t = literalText(n);
    if (t !== null) {
      literals.push(t);
      for (const m of t.matchAll(/[?&](\w+)=/g)) sent.add(m[1]);
    }
    if (isSetCall(n) && n.arguments[0] && ts.isStringLiteralLike(n.arguments[0])) sent.add(n.arguments[0].text);
    if (ts.isNewExpression(n) && ts.isIdentifier(n.expression) && n.expression.text === 'URLSearchParams') {
      const a = n.arguments?.[0];
      if (a && ts.isObjectLiteralExpression(a)) {
        for (const p of a.properties) {
          if ((ts.isPropertyAssignment(p) || ts.isShorthandPropertyAssignment(p)) && (ts.isIdentifier(p.name) || ts.isStringLiteral(p.name))) sent.add(p.name.text);
        }
      }
    }
    if (ts.isForOfStatement(n) && ts.isVariableDeclarationList(n.initializer) && n.initializer.declarations.length === 1) {
      const v = n.initializer.declarations[0].name;
      let arr: ts.Expression = n.expression;
      while (ts.isAsExpression(arr) || ts.isParenthesizedExpression(arr)) arr = arr.expression;
      if (ts.isIdentifier(v) && ts.isArrayLiteralExpression(arr)) {
        let used = false;
        const inBody = (b: ts.Node) => {
          if (isSetCall(b) && b.arguments[0] && ts.isIdentifier(b.arguments[0]) && b.arguments[0].text === v.text) used = true;
          ts.forEachChild(b, inBody);
        };
        inBody(n.statement);
        if (used) for (const e of arr.elements) if (ts.isStringLiteralLike(e)) sent.add(e.text);
      }
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return { literals, sent };
}

/** 清单 + 前端源码（文件名 → 内容）+ 登记表 → 问题 */
export function problems(endpoints: Record<string, string[]>, files: Record<string, string>, allow: Record<string, string>): string[] {
  const scans = Object.entries(files).map(([f, code]) => [f, scan(f, code)] as const);
  const bad: string[] = [];
  const seen = new Set<string>();
  for (const [path, params] of Object.entries(endpoints)) {
    const re = pathRegex(path);
    const callers = scans.filter(([, s]) => s.literals.some((l) => re.test(l)));
    const sent = new Set(callers.flatMap(([, s]) => [...s.sent]));
    for (const p of params) {
      const key = `${path} ${p}`;
      seen.add(key);
      if (Object.prototype.hasOwnProperty.call(allow, key) || sent.has(p)) continue;
      bad.push(`${key}：${callers.length ? `调这个接口的文件 ${callers.map(([f]) => f).join('、')} 没有发这个参数` : '后台前端没有调这个接口'}——给页面加上入口，或者登记进 ALLOW 写明为什么不用`);
    }
  }
  for (const [k, why] of Object.entries(allow)) {
    if (!seen.has(k)) bad.push(`ALLOW 里的 ${k} 不在清单里（删掉这条）`);
    if (!why.trim()) bad.push(`ALLOW 里的 ${k} 没写理由`);
  }
  return bad;
}

function sources(dir: string, out: Record<string, string> = {}): Record<string, string> {
  for (const n of readdirSync(dir)) {
    const p = join(dir, n);
    if (statSync(p).isDirectory()) sources(p, out);
    else if (/\.tsx?$/.test(n) && !/\.test\.tsx?$/.test(n) && !n.endsWith('.d.ts')) out[relative(SRC, p)] = readFileSync(p, 'utf8');
  }
  return out;
}

test('M7（C165）：清单里每个后台 GET 接口的每个查询参数，调它的前端文件都真的发了，或者登记了理由', () => {
  const files = sources(SRC);
  expect(Object.keys(files)).toContain('pages/AuditPage.tsx');
  expect(Object.keys(manifest.endpoints)).toContain('/api/admin/audit');
  expect(problems(manifest.endpoints, files, ALLOW)).toEqual([]);
});

const GOOD = `
  const ps = new URLSearchParams({ a: '1', 'b': x });
  ps.set('c', v);
  ps.append("d", v);
  for (const k of ['e', 'f'] as const) {
    if (f[k]) ps.set(k, f[k]);
  }
  api(\`/api/admin/h1?\${ps}&i=\${x}\`);
  api(\`/api/admin/h2/\${id}?k=\${k}\`);
`;
const EPS = { '/api/admin/h1': ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j'], '/api/admin/h2/{id}': ['k'], '/api/admin/h3': ['m'] };

test('M7 反例：参数只在类型定义 / 表格列里、只在注释里、只在没调这个接口的文件里、for 循环里没 set、前端只调了 /h3/sub，都报；四种正经写法不报', () => {
  const caller = `${GOOD}
    interface Row { g: string }
    const cols = [{ dataIndex: 'g', title: 'g=' }];
    // ps.set('h', v);
    /* ps.set('j', v); */
    for (const k of ['h'] as const) console.log(k);
    api(\`/api/admin/h3/sub?m=1\`);
  `;
  const other = "ps.set('j', v); ps.set('h', v); ps.set('m', v); ps.set('g', v);";
  const bad = problems(EPS, { 'caller.tsx': caller, 'other.ts': other }, {});
  expect(bad.map((b) => b.split('：')[0]).sort()).toEqual(['/api/admin/h1 g', '/api/admin/h1 h', '/api/admin/h1 j', '/api/admin/h3 m']);
  expect(bad.find((b) => b.startsWith('/api/admin/h3 m'))).toContain('没有调这个接口');
});

test('M7 反例：ALLOW 登记了不在清单里的参数、没写理由，都报；登记了的参数不再报', () => {
  const bad = problems(EPS, { 'caller.tsx': GOOD }, { '/api/admin/h1 g': '测试', '/api/admin/h1 h': ' ', '/api/admin/h1 j': 'x', '/api/admin/h3 m': 'x', '/api/admin/h1 nothing': '不存在' });
  expect(bad.sort()).toEqual(['ALLOW 里的 /api/admin/h1 h 没写理由', 'ALLOW 里的 /api/admin/h1 nothing 不在清单里（删掉这条）'].sort());
});
