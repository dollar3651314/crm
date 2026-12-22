// 机器检查 M7 的前端一半（C165；PR #18 产品审查 🟡7b：后端支持按对象筛、页面没有入口——PR #17 之后同类第 2 次）。
// 清单 config/adminQueryParams.json 由后端 AdminParamsUsedTest 核对和控制器一字不差；这里核对清单里每个接口的每个查询参数，
// 在"请求这个接口的那个网址"里真的发出去了，或者登记在 ALLOW 里写明理由。用 TypeScript 编译器读源码（语法树 + 符号表），不用正则读 TS
// （问题索引《机器检查自己能被绕过》第 6 次的做法），注释天然不算。
//
// 按"这次请求"算，不按"文件"算（PR #18 测试审查 🟡6：原来同一个文件里给别的接口发的参数、随便一个字面量里的 ?名字= 都能冒充）：
//   1. 找请求网址：字符串 / 模板字面量，内容是这个接口的路径（{id} 对应模板里的 ${…} 或一段字面量），后面紧跟 ?、${…} 或结尾；
//   2. 只看这个网址表达式本身：它自己（和嵌套在里面的模板）的 ?名字= / &名字=；${…} 里引用的变量顺着声明找下去（符号表认同一个变量，
//      同名的别的变量不算）：是 new URLSearchParams({ 名字: … }) 就取它的键，再加上对【这个变量】的 .set('名字') / .append('名字')、
//      以及 for (const k of ['名字', …]) 里对它的 .set(k)；是别的表达式（range.toString()、三目……）就接着往里找。
// 看不到的：参数在别的文件 / 共用函数里 set（共用函数只返回值，调用方自己按名字 set）；网址先存进对象再传；发了但值永远是空的；
//   入口藏在永远走不到的条件里——这些靠截图和产品审查。这些都是"多报"方向，不会漏报。
import ts from 'typescript';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import manifest from './config/adminQueryParams.json';

/** 不用前端发的参数（"接口 参数" → 理由）；每条都要对得上清单 */
const ALLOW: Record<string, string> = {};

/** vitest 在 web/admin 下跑 */
const SRC = join(process.cwd(), 'src');
const ROOT = '/m7/';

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

const isSetCall = (n: ts.Node): n is ts.CallExpression & { expression: ts.PropertyAccessExpression } =>
  ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && ['set', 'append'].includes(n.expression.name.text);

const strip = (e: ts.Expression): ts.Expression => {
  let x = e;
  while (ts.isAsExpression(x) || ts.isParenthesizedExpression(x) || ts.isNonNullExpression(x)) x = x.expression;
  return x;
};

/** 内存里的源码 → 程序（只为了符号表：不读类型库、不解析 import） */
function program(files: Record<string, string>): ts.Program {
  const host = ts.createCompilerHost({}, true);
  const key = (fn: string) => (fn.startsWith(ROOT) ? fn.slice(ROOT.length) : null);
  host.getSourceFile = (fn, lv) => {
    const k = key(fn);
    if (k === null || !(k in files)) return undefined;
    return ts.createSourceFile(fn, files[k], lv, true, fn.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
  };
  host.fileExists = (fn) => {
    const k = key(fn);
    return k !== null && k in files;
  };
  host.readFile = (fn) => {
    const k = key(fn);
    return k === null ? undefined : files[k];
  };
  return ts.createProgram(Object.keys(files).map((f) => ROOT + f), { noLib: true, noResolve: true, jsx: ts.JsxEmit.Preserve, types: [] }, host);
}

/** 一处请求网址真正带上的参数 */
function sentBy(url: ts.Node, checker: ts.TypeChecker): Set<string> {
  const sent = new Set<string>();
  const seen = new Set<ts.Symbol>();
  const symOf = (n: ts.Node) => {
    const s = checker.getSymbolAtLocation(n);
    return s && s.flags & ts.SymbolFlags.Alias ? checker.getAliasedSymbol(s) : s;
  };
  /** for (const k of ['a', 'b']) 里的 k → ['a', 'b'] */
  const loopValues = (id: ts.Identifier): string[] => {
    const d = symOf(id)?.valueDeclaration;
    if (!d || !ts.isVariableDeclaration(d) || !ts.isVariableDeclarationList(d.parent) || !ts.isForOfStatement(d.parent.parent)) return [];
    const arr = strip(d.parent.parent.expression);
    return ts.isArrayLiteralExpression(arr) ? arr.elements.filter(ts.isStringLiteralLike).map((e) => e.text) : [];
  };
  const follow = (id: ts.Identifier) => {
    const sym = symOf(id);
    if (!sym || seen.has(sym)) return;
    seen.add(sym);
    const d = sym.valueDeclaration;
    if (!d || !ts.isVariableDeclaration(d) || !d.initializer) return;
    const init = strip(d.initializer);
    if (ts.isNewExpression(init) && ts.isIdentifier(init.expression) && init.expression.text === 'URLSearchParams') {
      const a = init.arguments?.[0];
      if (a && ts.isObjectLiteralExpression(a)) {
        for (const p of a.properties) {
          if ((ts.isPropertyAssignment(p) || ts.isShorthandPropertyAssignment(p)) && (ts.isIdentifier(p.name) || ts.isStringLiteral(p.name))) sent.add(p.name.text);
        }
      }
      // 对【这个变量】的 set / append（同名的别的变量符号不同，不算）
      const visit = (n: ts.Node) => {
        if (isSetCall(n) && ts.isIdentifier(n.expression.expression) && symOf(n.expression.expression) === sym && n.arguments[0]) {
          const a0 = n.arguments[0];
          if (ts.isStringLiteralLike(a0)) sent.add(a0.text);
          else if (ts.isIdentifier(a0)) for (const v of loopValues(a0)) sent.add(v);
        }
        ts.forEachChild(n, visit);
      };
      visit(d.getSourceFile());
      return;
    }
    walk(init);
  };
  const walk = (n: ts.Node) => {
    const t = literalText(n);
    if (t !== null) for (const m of t.matchAll(/[?&](\w+)=/g)) sent.add(m[1]);
    if (ts.isIdentifier(n)) follow(n);
    ts.forEachChild(n, walk);
  };
  walk(url);
  return sent;
}

/** 清单 + 前端源码（文件名 → 内容）+ 登记表 → 问题 */
export function problems(endpoints: Record<string, string[]>, files: Record<string, string>, allow: Record<string, string>): string[] {
  const prog = program(files);
  const checker = prog.getTypeChecker();
  const urls: { file: string; node: ts.Node; text: string }[] = [];
  for (const sf of prog.getSourceFiles()) {
    const file = sf.fileName.slice(ROOT.length);
    const visit = (n: ts.Node) => {
      const t = literalText(n);
      if (t !== null) urls.push({ file, node: n, text: t });
      ts.forEachChild(n, visit);
    };
    visit(sf);
  }
  const bad: string[] = [];
  const seen = new Set<string>();
  for (const [path, params] of Object.entries(endpoints)) {
    const re = pathRegex(path);
    const calls = urls.filter((u) => re.test(u.text));
    const sent = new Set(calls.flatMap((c) => [...sentBy(c.node, checker)]));
    for (const p of params) {
      const key = `${path} ${p}`;
      seen.add(key);
      if (Object.prototype.hasOwnProperty.call(allow, key) || sent.has(p)) continue;
      const files = [...new Set(calls.map((c) => c.file))];
      bad.push(`${key}：${calls.length ? `${files.join('、')} 里请求这个接口的网址没有带这个参数` : '后台前端没有调这个接口'}——给页面加上入口，或者登记进 ALLOW 写明为什么不用`);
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

test('M7（C165）：清单里每个后台 GET 接口的每个查询参数，请求它的网址都真的带上了，或者登记了理由', () => {
  const files = sources(SRC);
  expect(Object.keys(files)).toContain('pages/AuditPage.tsx');
  expect(Object.keys(manifest.endpoints)).toContain('/api/admin/audit');
  expect(problems(manifest.endpoints, files, ALLOW)).toEqual([]);
});

const GOOD = `
  declare const x: string, v: string, id: number, k: string, f: Record<string, string>;
  const ps = new URLSearchParams({ a: '1', 'b': x });
  ps.set('c', v);
  ps.append("d", v);
  for (const k2 of ['e', 'f'] as const) {
    if (f[k2]) ps.set(k2, f[k2]);
  }
  api(\`/api/admin/h1?\${ps}&i=\${x}\`);
  api(\`/api/admin/h2/\${id}?k=\${k}\`);
`;
const EPS = { '/api/admin/h1': ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j'], '/api/admin/h2/{id}': ['k'], '/api/admin/h3': ['m'] };
const bad = (files: Record<string, string>, eps: Record<string, string[]> = EPS) => problems(eps, files, {}).map((b) => b.split('：')[0]).sort();

test('M7 正例：URLSearchParams 的键、对它的 set / append、for 循环里对它 set、网址里的 &名字=、经过 toString / 三目 / 别的变量传进网址，都算', () => {
  expect(bad({ 'caller.tsx': GOOD }, { '/api/admin/h1': ['a', 'b', 'c', 'd', 'e', 'f', 'i'], '/api/admin/h2/{id}': ['k'] })).toEqual([]);
  const indirect = `
    declare const ok: boolean;
    const range = new URLSearchParams();
    for (const k of ['g', 'h'] as const) range.set(k, '1');
    const key = range.toString();
    api(\`/api/admin/h1\${key ? \`?\${key}\` : ''}\`);
  `;
  expect(bad({ 'a.tsx': indirect }, { '/api/admin/h1': ['g', 'h'] })).toEqual([]);
});

test('M7 反例（PR #18 测试审查 🟡6 的绕过）：同一文件给别的接口发的参数、随便一个字面量里的 ?名字=、同名的另一个变量 set 的、别的文件 set 的，都不算', () => {
  const caller = `${GOOD}
    // ① 同一个文件给 /h3 的请求 set 了 g（原来按文件汇总就算 /h1 也发了）
    const other = new URLSearchParams();
    other.set('g', '1');
    other.set('m', '1');
    api(\`/api/admin/h3?\${other}\`);
    // ② 随便一个字面量里写 ?h=
    const help = '/help?h=1';
    // ③ 内层同名的 ps（不是网址用的那个）
    function inner() { const ps = new URLSearchParams(); ps.set('j', '1'); return ps; }
  `;
  const otherFile = "const ps = new URLSearchParams(); ps.set('j', '1'); ps.set('h', '1');";
  expect(bad({ 'caller.tsx': caller, 'other.ts': otherFile })).toEqual(['/api/admin/h1 g', '/api/admin/h1 h', '/api/admin/h1 j']);
});

test('M7 反例：参数只在类型定义 / 表格列里、只在注释里、for 循环里没 set、前端只调了 /h3/sub，都报', () => {
  const caller = `${GOOD}
    interface Row { g: string }
    const cols = [{ dataIndex: 'g', title: 'g=' }];
    // ps.set('h', v);
    /* ps.set('j', v); */
    for (const q of ['h'] as const) console.log(q);
    api(\`/api/admin/h3/sub?m=1\`);
  `;
  const b = problems(EPS, { 'caller.tsx': caller }, {});
  expect(b.map((x) => x.split('：')[0]).sort()).toEqual(['/api/admin/h1 g', '/api/admin/h1 h', '/api/admin/h1 j', '/api/admin/h3 m']);
  expect(b.find((x) => x.startsWith('/api/admin/h3 m'))).toContain('没有调这个接口');
});

test('M7 反例：ALLOW 登记了不在清单里的参数、没写理由，都报；登记了的参数不再报', () => {
  const b = problems(EPS, { 'caller.tsx': GOOD }, { '/api/admin/h1 g': '测试', '/api/admin/h1 h': ' ', '/api/admin/h1 j': 'x', '/api/admin/h3 m': 'x', '/api/admin/h1 nothing': '不存在' });
  expect(b.sort()).toEqual(['ALLOW 里的 /api/admin/h1 h 没写理由', 'ALLOW 里的 /api/admin/h1 nothing 不在清单里（删掉这条）'].sort());
});

/**
 * 机器检查 M8（第 6 批 B6-9，#123 审查）："前端显式发"的列表页（清单 explicitSpan）必须调 explicitSpanParams、不能调 spanParams，
 * 页面要请求登记的接口，接口参数里要有 span / from / to。按语法树找调用（注释、字符串里出现这个名字不算）。
 * 看不到的：页面调了 explicitSpanParams 但结果没 set 进这个接口的网址（M7 和页面用例"首次请求带 span=30d"兜着）。
 */
export function explicitProblems(explicit: Record<string, unknown>, endpoints: Record<string, string[]>, files: Record<string, string>): string[] {
  const bad: string[] = [];
  for (const [id, v] of Object.entries(explicit)) {
    if (id.startsWith('_')) continue;
    const { endpoint, files: fs } = v as { endpoint: string; files: string[] };
    const params = endpoints[endpoint] ?? [];
    for (const p of ['span', 'from', 'to']) if (!params.includes(p)) bad.push(`${id}：接口 ${endpoint} 的参数清单里没有 ${p}`);
    const re = pathRegex(endpoint);
    for (const f of fs) {
      const src = files[f];
      if (src === undefined) {
        bad.push(`${id}：页面 ${f} 不存在`);
        continue;
      }
      const sf = ts.createSourceFile(f, src, ts.ScriptTarget.Latest, true, f.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
      const called = new Set<string>();
      const imported = new Set<string>();
      let requests = false;
      const visit = (n: ts.Node) => {
        if (ts.isCallExpression(n) && ts.isIdentifier(n.expression)) called.add(n.expression.text);
        // 改名导入（import { spanParams as explicitSpanParams }）按原名算：调到的是 spanParams
        if (ts.isImportSpecifier(n)) {
          const orig = (n.propertyName ?? n.name).text;
          if (orig === 'spanParams') called.add('spanParams');
          if (orig !== n.name.text && n.name.text === 'explicitSpanParams') imported.add(n.name.text);
        }
        const t = literalText(n);
        if (t !== null && re.test(t)) requests = true;
        ts.forEachChild(n, visit);
      };
      visit(sf);
      if (!requests) bad.push(`${id}：${f} 没有请求 ${endpoint}`);
      if (!called.has('explicitSpanParams') || imported.has('explicitSpanParams')) bad.push(`${id}：${f} 没有调 explicitSpanParams（"前端显式发"的列表没选时间也要发默认 span）`);
      if (called.has('spanParams')) bad.push(`${id}：${f} 调了 spanParams（没选 / 自定义没填日期时不发时间参数，后端会不筛），改用 explicitSpanParams`);
    }
  }
  return bad;
}

test('M8（B6-9）："前端显式发"的列表页都用 explicitSpanParams、不用 spanParams，接口参数里有 span / from / to', () => {
  const files = sources(SRC);
  expect(Object.keys(manifest.explicitSpan)).toContain('L1');
  expect(explicitProblems(manifest.explicitSpan, manifest.endpoints, files)).toEqual([]);
});

test('M8 反例：页面用 spanParams（含改名导入成 explicitSpanParams）、没调 explicitSpanParams（只在注释里写）、没请求这个接口、接口没有 span 参数、页面文件不存在，都报', () => {
  const eps = { '/api/admin/x': ['size', 'span', 'from', 'to'], '/api/admin/y': ['size'] };
  const files = {
    'a.tsx': "const p = spanParams(f); api(`/api/admin/x?${p}`);",
    'b.tsx': "// explicitSpanParams(f)\nconst p = explicitSpanParams(f); api('/api/admin/other?size=1');",
    'c.tsx': "const p = explicitSpanParams(f); api(`/api/admin/y?${p}`);",
    'ok.tsx': "const p = explicitSpanParams(f); api(`/api/admin/x?${p}`);",
    'e.tsx': "import { spanParams as explicitSpanParams } from './ListFilters';\nconst p = explicitSpanParams(f); api(`/api/admin/x?${p}`);",
  };
  const got = explicitProblems({
    _说明: 'x', A: { endpoint: '/api/admin/x', files: ['a.tsx'] }, B: { endpoint: '/api/admin/x', files: ['b.tsx'] },
    C: { endpoint: '/api/admin/y', files: ['c.tsx'] }, E: { endpoint: '/api/admin/x', files: ['e.tsx'] }, D: { endpoint: '/api/admin/x', files: ['nope.tsx'] }, OK: { endpoint: '/api/admin/x', files: ['ok.tsx'] },
  }, eps, files);
  expect(got.map((b) => b.split('：')[0]).sort()).toEqual(['A', 'A', 'B', 'C', 'C', 'C', 'D', 'E', 'E']);
  expect(got.join('\n')).not.toContain('OK：');
});
