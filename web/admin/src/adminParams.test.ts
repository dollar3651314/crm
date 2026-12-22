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
import { join, posix, relative } from 'node:path';
import manifest from './config/adminQueryParams.json';

// 整个文件 30 秒超时（B6-9f）：M7 / M8 每次都用 TypeScript 编译器把后台源码整个读一遍、建符号表，登记的列表越多越慢，
// 机器忙时默认 5 秒会误红（只改超时，断言没动）
vi.setConfig({ testTimeout: 30_000 });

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
 * 机器检查 M8（第 6 批 B6-9，#123 审查；B6-9b 复审 🟡 改用类型检查器）："前端显式发"的列表页（清单 explicitSpan）：
 *   1. 每处请求登记接口的列表网址（接口路径后面跟 ? 或 ${…}）都要顺着变量（初始值、对它的 .set / .append 的实参）找到一次对
 *      components/ListFilters 里 explicitSpanParams 声明的调用——用类型检查器解析（改名导入、re-export、命名空间导入都按真正的声明认），
 *      页面里本地同名函数、包了一层的 hook 都不算；一个文件里几个接口各自核对，不是"文件里调过一次就算"；
 *   2. 页面不许以任何形式引用 spanParams（解析到 ListFilters 的 spanParams 声明的任何名字、字面写出 spanParams 的标识符 / 字符串），
 *      也不许动态 import ListFilters（拿到模块对象后可以拼名字取）；
 *   3. 页面的测试文件（同名 .test.tsx，或清单里的 tests）里，每个接口都要有一个"接口路径 + span=30d"的字面网址（首次请求带默认时间段）。
 * 看不到的（都是"多报"方向）：网址先存进对象再传、参数在别的文件里 set、explicitSpanParams 的结果经过函数参数传进来——这些写法页面不用。
 */
const M8_ROOT = '/m8/';
const LISTFILTERS = 'components/ListFilters';

/** 内存里的源码 → 程序：只解析相对路径的 import（第三方库不读），类型检查器才能把改名 / re-export / 命名空间导入解析到真正的声明 */
function resolvingProgram(files: Record<string, string>, roots: string[]): ts.Program {
  const host = ts.createCompilerHost({}, true);
  const key = (fn: string) => (fn.startsWith(M8_ROOT) ? fn.slice(M8_ROOT.length) : null);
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
  host.resolveModuleNames = (names, containing) =>
    names.map((n) => {
      if (!n.startsWith('.')) return undefined;
      const base = posix.normalize(posix.join(posix.dirname(containing.slice(M8_ROOT.length)), n));
      for (const ext of ['.ts', '.tsx', '/index.ts', '/index.tsx']) {
        if (base + ext in files) return { resolvedFileName: M8_ROOT + base + ext, extension: ext.endsWith('x') ? ts.Extension.Tsx : ts.Extension.Ts };
      }
      return undefined;
    });
  return ts.createProgram(roots.map((f) => M8_ROOT + f), { noLib: true, types: [], jsx: ts.JsxEmit.Preserve, module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 }, host);
}

/** 符号一直顺着别名（导入、re-export、改名）找到真正的声明 */
function realDecl(checker: ts.TypeChecker, n: ts.Node): ts.Declaration | undefined {
  let s = checker.getSymbolAtLocation(n);
  // getAliasedSymbol 一次就顺着整条别名链（导入 → re-export → 改名）找到最终的声明
  if (s && s.flags & ts.SymbolFlags.Alias) s = checker.getAliasedSymbol(s);
  return s?.valueDeclaration ?? s?.declarations?.[0];
}

/** 声明是不是 file（默认 ListFilters）里叫 name 的那个函数 */
function isListFiltersFn(d: ts.Declaration | undefined, name: string, file = LISTFILTERS): boolean {
  if (!d || !ts.isFunctionDeclaration(d) || d.name?.text !== name) return false;
  const f = d.getSourceFile().fileName.slice(M8_ROOT.length).replace(/\.tsx?$/, '');
  return f === file;
}

/**
 * 第 4 条（#125 审查：时间段记 sessionStorage、超 12 个月前端拦、空状态说明，这类缺口第 3 次，C165 改成机器检查）：
 * 登记页面要么用 DataList（里面都有），要么三样都引用到 ListFilters 的声明：useSpanState、rangeTooLong、ListEmpty。
 */
const KIT = ['useSpanState', 'rangeTooLong', 'ListEmpty'] as const;
function kitMissing(sf: ts.SourceFile, checker: ts.TypeChecker): string[] {
  const used = new Set<string>();
  let dataList = false;
  const visit = (n: ts.Node) => {
    // #127 审查 🟡1c：要出现在调用位置（useSpanState(…) / rangeTooLong(…)）或 JSX 标签（<ListEmpty … /> / <DataList … />），光引用不算
    const p = n.parent;
    const site = ts.isIdentifier(n) && p && ((ts.isCallExpression(p) && p.expression === n) || ((ts.isJsxOpeningElement(p) || ts.isJsxSelfClosingElement(p)) && p.tagName === n));
    if (site) {
      const d = realDecl(checker, n);
      if (isListFiltersFn(d, 'DataList', 'components/DataList')) dataList = true;
      for (const k of KIT) if (isListFiltersFn(d, k)) used.add(k);
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return dataList ? [] : KIT.filter((k) => !used.has(k));
}

/**
 * 网址表达式的文字（#127 审查 🟡1a）：字面量照抄；模板里 ${…} 是常量（const X = '…'）就换成它的文字、别的换成 \0；
 * 标识符顺着 const 的初始值找；a + b 拼起来。认不出的给 null。
 */
function urlText(e: ts.Expression, checker: ts.TypeChecker, depth = 0): string | null {
  if (depth > 10) return null;
  const x = strip(e);
  if (ts.isStringLiteral(x) || ts.isNoSubstitutionTemplateLiteral(x)) return x.text;
  if (ts.isTemplateExpression(x)) return x.head.text + x.templateSpans.map((sp) => (urlText(sp.expression, checker, depth + 1) ?? '\0') + sp.literal.text).join('');
  if (ts.isBinaryExpression(x) && x.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    const a = urlText(x.left, checker, depth + 1);
    const b = urlText(x.right, checker, depth + 1);
    return a === null && b === null ? null : (a ?? '\0') + (b ?? '\0');
  }
  if (ts.isIdentifier(x)) {
    const d = realDecl(checker, x);
    if (d && ts.isVariableDeclaration(d) && d.initializer && ts.isVariableDeclarationList(d.parent) && d.parent.flags & ts.NodeFlags.Const) return urlText(d.initializer, checker, depth + 1);
  }
  return null;
}

/** 这个网址表达式顺着变量能不能找到对 ListFilters.explicitSpanParams 的调用 */
function reachesExplicit(url: ts.Node, checker: ts.TypeChecker): boolean {
  const seen = new Set<ts.Symbol>();
  let found = false;
  const sf = url.getSourceFile();
  const walk = (n: ts.Node) => {
    if (found) return;
    if (ts.isCallExpression(n) && isListFiltersFn(realDecl(checker, n.expression), 'explicitSpanParams')) {
      found = true;
      return;
    }
    if (ts.isIdentifier(n)) {
      const sym = checker.getSymbolAtLocation(n);
      if (sym && !seen.has(sym) && !(sym.flags & ts.SymbolFlags.Alias)) {
        seen.add(sym);
        const d = sym.valueDeclaration;
        if (d && ts.isVariableDeclaration(d) && d.getSourceFile() === sf) {
          if (d.initializer) walk(d.initializer);
          // 对【这个变量】的 .set / .append：实参里的变量接着找
          const visit = (m: ts.Node) => {
            if (isSetCall(m) && ts.isIdentifier(m.expression.expression) && checker.getSymbolAtLocation(m.expression.expression) === sym) m.arguments.forEach(walk);
            ts.forEachChild(m, visit);
          };
          visit(sf);
        }
      }
    }
    ts.forEachChild(n, walk);
  };
  walk(url);
  return found;
}

/*
 * 静态检查的边界（#129 审查 🟡②，记待统一修复，靠页面用例"首次请求带 span=30d"兜）：下面这些写法 M8 认不出，不算它的保证范围——
 * a4 网址放在 let 变量里（只顺着 const 找）；a5 api 换了别名调用（const get = api; get(url)）；a7 网址路径从对象属性拼（PATHS.list）；
 * c2 三样必用写在走不到的分支里（if (false) { useSpanState(...) }）；d3～d5 测试网址经过函数返回、数组 / 对象属性值、模板拼接后再用作打桩键或 expect。
 * b explicitSpanParams 的结果有没有真的当参数发出去，同样只靠页面用例。
 */
export function explicitProblems(explicit: Record<string, unknown>, endpoints: Record<string, string[]>, files: Record<string, string>, tests: Record<string, string> = {}): string[] {
  const bad: string[] = [];
  const entries = Object.entries(explicit).filter(([id]) => !id.startsWith('_')) as [string, { endpoint: string; files: string[]; tests?: string[] }][];
  const pages = [...new Set(entries.flatMap(([, v]) => v.files))].filter((f) => f in files);
  const prog = resolvingProgram(files, pages);
  const checker = prog.getTypeChecker();
  const banned = new Set<string>();
  for (const f of pages) {
    const sf = prog.getSourceFile(M8_ROOT + f)!;
    const visit = (n: ts.Node) => {
      if ((ts.isIdentifier(n) || ts.isStringLiteralLike(n)) && (n.text === 'spanParams' || isListFiltersFn(realDecl(checker, n), 'spanParams'))) banned.add(`${f}：引用了 spanParams（没选 / 自定义没填日期时不发时间参数，后端会不筛），改用 explicitSpanParams`);
      if (ts.isCallExpression(n) && n.expression.kind === ts.SyntaxKind.ImportKeyword) banned.add(`${f}：动态 import（拿到模块对象可以拼名字调 spanParams），改成静态 import { explicitSpanParams }`);
      ts.forEachChild(n, visit);
    };
    visit(sf);
    const miss = kitMissing(sf, checker);
    if (miss.length) banned.add(`${f}：没用 ${miss.join('、')}（时间段记 sessionStorage、自定义超 12 个月前端拦、空状态说明时间段 + 清除筛选；用 DataList 的不用另写）`);
  }
  bad.push(...banned);
  for (const [id, { endpoint, files: fs, tests: ts_ }] of entries) {
    const params = endpoints[endpoint] ?? [];
    for (const p of ['span', 'from', 'to']) if (!params.includes(p)) bad.push(`${id}：接口 ${endpoint} 的参数清单里没有 ${p}`);
    const re = pathRegex(endpoint);
    const listUrl = new RegExp(re.source.replace(/\(\?=\[\?\\0\]\|\$\)$/, '(?=[?\\0])'));
    for (const f of fs) {
      if (!(f in files)) {
        bad.push(`${id}：页面 ${f} 不存在`);
        continue;
      }
      const sf = prog.getSourceFile(M8_ROOT + f)!;
      const urls: ts.Node[] = [];
      const visit = (n: ts.Node) => {
        const t = literalText(n);
        if (t !== null && listUrl.test(t)) urls.push(n);
        // 实参是网址的 api() 调用：网址顺着常量拼出来（const URL = '/api/…'; api(`${URL}?${qs}`)）也算一次请求
        else if (ts.isCallExpression(n) && n.arguments[0] && !urls.includes(n.arguments[0])) {
          const callee = n.expression;
          const name = ts.isIdentifier(callee) ? callee.text : ts.isPropertyAccessExpression(callee) ? callee.name.text : '';
          const ut = name === 'api' ? urlText(n.arguments[0], checker) : null;
          // 网址本身就是带路径的字面量的，下面按字面量算过了，不重复算
          const lt = literalText(n.arguments[0]);
          if (ut !== null && !(lt !== null && listUrl.test(lt)) && listUrl.test(ut)) urls.push(n.arguments[0]);
        }
        ts.forEachChild(n, visit);
      };
      visit(sf);
      if (!urls.length) bad.push(`${id}：${f} 没有请求 ${endpoint}（带查询参数的列表网址）`);
      urls.forEach((u, i) => {
        if (!reachesExplicit(u, checker)) bad.push(`${id}：${f} 第 ${i + 1} 处请求 ${endpoint} 的网址没带上 ListFilters 的 explicitSpanParams（"前端显式发"的列表没选时间也要发默认 span）`);
      });
      // 页面测试里要有"接口 + span=30d"的字面网址
      const tfs = ts_ ?? [f.replace(/\.tsx?$/, '.test.tsx')];
      const hit = tfs.some((tf) => {
        const src = tests[tf];
        if (src === undefined) return false;
        const tsf = ts.createSourceFile(tf, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
        let ok = false;
        // #127 审查 🟡1d：网址要用在打桩的键（{ '网址': … } / { [常量]: … }）或 expect(…) 里，光写在注释、没用的常量里不算
        const inExpect = (n: ts.Node): boolean => {
          for (let p: ts.Node | undefined = n.parent; p; p = p.parent) {
            if (ts.isCallExpression(p) && ts.isIdentifier(p.expression) && p.expression.text === 'expect') return true;
            if (ts.isCallExpression(p) && ts.isPropertyAccessExpression(p.expression)) {
              let r: ts.Expression = p.expression;
              while (ts.isPropertyAccessExpression(r) || ts.isCallExpression(r)) r = ts.isCallExpression(r) ? r.expression : r.expression;
              if (ts.isIdentifier(r) && r.text === 'expect' && p.arguments.some((a) => a.pos <= n.pos && n.end <= a.end)) return true;
            }
          }
          return false;
        };
        const used = (n: ts.Node): boolean => {
          if (n.parent && ts.isPropertyAssignment(n.parent) && n.parent.name === n) return true;
          if (n.parent && ts.isComputedPropertyName(n.parent)) return true;
          if (inExpect(n)) return true;
          // const X = '网址'：X 用在打桩的键或 expect 里
          if (n.parent && ts.isVariableDeclaration(n.parent) && ts.isIdentifier(n.parent.name)) {
            const name = n.parent.name.text;
            let hit = false;
            const w = (m: ts.Node) => {
              if (!hit && ts.isIdentifier(m) && m.text === name && m !== (n.parent as ts.VariableDeclaration).name && (ts.isComputedPropertyName(m.parent) || inExpect(m))) hit = true;
              if (!hit) ts.forEachChild(m, w);
            };
            w(n.getSourceFile());
            return hit;
          }
          return false;
        };
        const v = (n: ts.Node) => {
          const t = literalText(n);
          if (t !== null && listUrl.test(t) && /[?&]span=30d(?=&|$|\0)/.test(t.slice(t.search(listUrl))) && used(n)) ok = true;
          if (!ok) ts.forEachChild(n, v);
        };
        v(tsf);
        return ok;
      });
      if (!hit) bad.push(`${id}：${tfs.join('、')} 里没有"${endpoint}…span=30d"的字面网址（首次请求带默认时间段要有用例）`);
    }
  }
  return bad;
}

/** 页面测试文件（M8 第 3 条） */
function testSources(dir: string, out: Record<string, string> = {}): Record<string, string> {
  for (const n of readdirSync(dir)) {
    const p = join(dir, n);
    if (statSync(p).isDirectory()) testSources(p, out);
    else if (/\.test\.tsx?$/.test(n)) out[relative(SRC, p)] = readFileSync(p, 'utf8');
  }
  return out;
}

test('M8（B6-9 / B6-9b）："前端显式发"的列表页每个接口的列表网址都带上 explicitSpanParams、不引用 spanParams，测试里有"接口 + span=30d"，接口参数里有 span / from / to', () => {
  const files = sources(SRC);
  expect(Object.keys(manifest.explicitSpan)).toContain('L1');
  expect(explicitProblems(manifest.explicitSpan, manifest.endpoints, files, testSources(SRC))).toEqual([]);
});

const LF_SRC = "export function spanParams(v: any) { return { span: v.span }; }\nexport function explicitSpanParams(v: any) { return { span: v.span ?? '30d' }; }\n"
  + "export function useSpanState(k: string) { return [{}, (v: any) => v]; }\nexport function rangeTooLong(v: any) { return !!v; }\nexport function ListEmpty(p: any) { return p; }\n";
const DL_SRC = "export function DataList(p: any) { return p; }\nexport { rangeTooLong } from './ListFilters';\n";
/** 页面都要有的三样（第 4 条） */
const KIT_USE = "import { useSpanState, rangeTooLong, ListEmpty } from '../components/ListFilters';\nexport const kit = () => { useSpanState('k'); rangeTooLong({}); return <ListEmpty />; };\n";
const OK_PAGE = (ep: string, imp = "import { explicitSpanParams } from '../components/ListFilters';") =>
  `${imp}\n${KIT_USE}export function load(f: any) {\n  const qs = new URLSearchParams();\n  const sp = explicitSpanParams(f);\n  for (const k of ['span', 'from', 'to'] as const) { const v = sp[k]; if (v) qs.set(k, v); }\n  return api(\`${ep}?\${qs.toString()}\`);\n}\n`;
const TEST_OK = (ep: string) => `loggedIn({ '${ep}?size=20&span=30d': () => 1 });\n`;

/** 跑一个反例：页面 pages/p.tsx 登记接口 eps（第一个默认），额外文件 extra */
function m8(page: string, extra: Record<string, string> = {}, eps = ['/api/admin/x'], test: string = eps.map(TEST_OK).join('')) {
  const explicit = Object.fromEntries(eps.map((e, i) => [`E${i}`, { endpoint: e, files: ['pages/p.tsx'] }]));
  const endpoints = Object.fromEntries(eps.map((e) => [e, ['size', 'span', 'from', 'to']]));
  return explicitProblems(explicit, endpoints, { 'components/ListFilters.tsx': LF_SRC, 'components/DataList.tsx': DL_SRC, 'pages/p.tsx': page, ...extra }, { 'pages/p.test.tsx': test });
}

test('M8 正例：直接导入、命名空间导入（LF.explicitSpanParams）都认；测试有"接口 + span=30d"', () => {
  expect(m8(OK_PAGE('/api/admin/x'))).toEqual([]);
  const ns = OK_PAGE('/api/admin/x', "import * as LF from '../components/ListFilters';").replace('= explicitSpanParams(f)', '= LF.explicitSpanParams(f)');
  expect(m8(ns)).toEqual([]);
});

test('M8 复审 7 个必拦反例（B6-9b）：改名导入、本地同名函数、re-export 改名、命名空间调 spanParams、动态 import、包一层 hook、一个文件多个接口只调一次', () => {
  // 1 改名导入：import { spanParams as explicitSpanParams }
  expect(m8(OK_PAGE('/api/admin/x', "import { spanParams as explicitSpanParams } from '../components/ListFilters';")).join('\n')).toMatch(/引用了 spanParams[\s\S]*没带上 ListFilters 的 explicitSpanParams/);
  // 2 本地同名函数：不是 ListFilters 的声明
  const local = OK_PAGE('/api/admin/x', 'function explicitSpanParams(v: any) { return { span: v.span }; }');
  expect(m8(local)).toEqual([expect.stringContaining('没带上 ListFilters 的 explicitSpanParams')]);
  // 3 re-export 改名：别的文件 export { spanParams as explicitSpanParams }
  const re = { 'pages/re.ts': "export { spanParams as explicitSpanParams } from '../components/ListFilters';\n" };
  expect(m8(OK_PAGE('/api/admin/x', "import { explicitSpanParams } from './re';"), re).join('\n')).toMatch(/引用了 spanParams[\s\S]*没带上/);
  // 4 命名空间导入调 LF.spanParams
  const ns = OK_PAGE('/api/admin/x', "import * as LF from '../components/ListFilters';").replace('= explicitSpanParams(f)', '= LF.spanParams(f)');
  expect(m8(ns).join('\n')).toMatch(/引用了 spanParams[\s\S]*没带上/);
  // 4b 命名空间导入用拼出来的名字（字面里没有 spanParams 这个词）：拿不到 explicitSpanParams 的调用，照样拦
  const ns2 = OK_PAGE('/api/admin/x', "import * as LF from '../components/ListFilters';").replace('= explicitSpanParams(f)', "= (LF as any)['span' + 'Params'](f)");
  expect(m8(ns2)).toEqual([expect.stringContaining('没带上')]);
  // 5 动态 import
  const dyn = OK_PAGE('/api/admin/x', '').replace('const sp = explicitSpanParams(f);', "const sp = (await import('../components/ListFilters')).spanParams(f);").replace('export function', 'export async function');
  expect(m8(dyn).join('\n')).toMatch(/动态 import[\s\S]*没带上/);
  // 6 包一层 hook：页面调 useSpan()，hook 里用 spanParams
  const hook = { 'pages/useSpan.ts': "import { spanParams } from '../components/ListFilters';\nexport const useSpan = (v: any) => spanParams(v);\n" };
  expect(m8(OK_PAGE('/api/admin/x', "import { useSpan as explicitSpanParams } from './useSpan';"), hook)).toEqual([expect.stringContaining('没带上')]);
  expect(m8(OK_PAGE('/api/admin/x', "import { useSpan } from './useSpan';").replace('= explicitSpanParams(f)', '= useSpan(f)'), hook)).toEqual([expect.stringContaining('没带上')]);
  // 7 一个文件两个接口，只有一个网址带了 explicitSpanParams（同一个函数里调过一次也不算另一个的）
  const two = OK_PAGE('/api/admin/x') + "export function load2(f: any) {\n  const qs = new URLSearchParams();\n  qs.set('size', '20');\n  const sp = explicitSpanParams(f);\n  void sp;\n  return api(`/api/admin/y?${qs.toString()}`);\n}\n";
  expect(m8(two, {}, ['/api/admin/x', '/api/admin/y'])).toEqual([expect.stringMatching(/^E1：.*第 1 处请求 \/api\/admin\/y/)]);
});

test('M8 其他反例：测试里没有"接口 + span=30d"（只有别的接口的 / span=7d 的不算）、没请求接口、接口参数清单没 span、页面不存在，都报', () => {
  expect(m8(OK_PAGE('/api/admin/x'), {}, ['/api/admin/x'], "const U = '/api/admin/x?size=20&span=7d'; const V = '/api/admin/xy?span=30d';")).toEqual([expect.stringContaining('span=30d"的字面网址')]);
  expect(m8(OK_PAGE('/api/admin/z'), {}, ['/api/admin/x'])).toEqual([expect.stringContaining('没有请求 /api/admin/x')]);
  const got = explicitProblems({ _说明: 'x', A: { endpoint: '/api/admin/y', files: ['pages/p.tsx'] }, D: { endpoint: '/api/admin/x', files: ['nope.tsx'] } },
    { '/api/admin/x': ['span', 'from', 'to'], '/api/admin/y': ['size'] }, { 'components/ListFilters.tsx': LF_SRC, 'pages/p.tsx': OK_PAGE('/api/admin/y') }, { 'pages/p.test.tsx': TEST_OK('/api/admin/y') });
  expect(got.map((b) => b.split('：')[0]).sort()).toEqual(['A', 'A', 'A', 'D']);
});

test('M8 第 4 条（#125 审查，同类第 3 次改机器检查）：登记页面没用 useSpanState / rangeTooLong / ListEmpty（含本地同名、只在注释里写）要报；用 DataList 的、从 DataList 转导出的 rangeTooLong 都认', () => {
  const noKit = (p: string) => p.replace(KIT_USE, '');
  expect(m8(noKit(OK_PAGE('/api/admin/x')))).toEqual([expect.stringContaining('没用 useSpanState、rangeTooLong、ListEmpty')]);
  const local = noKit(OK_PAGE('/api/admin/x')) + "// useSpanState rangeTooLong\nfunction useSpanState() { return 1; }\nfunction rangeTooLong() { return 1; }\nfunction ListEmpty() { return 1; }\nexport const k = () => { useSpanState(); rangeTooLong(); return <ListEmpty />; };\n";
  expect(m8(local)).toEqual([expect.stringContaining('没用 useSpanState、rangeTooLong、ListEmpty')]);
  const two = OK_PAGE('/api/admin/x').replace('useSpanState, rangeTooLong, ListEmpty', 'useSpanState, ListEmpty').replace('rangeTooLong({}); ', '');
  expect(m8(two)).toEqual([expect.stringMatching(/没用 rangeTooLong（/)]);
  const viaDl = OK_PAGE('/api/admin/x').replace("import { useSpanState, rangeTooLong, ListEmpty } from '../components/ListFilters';", "import { useSpanState, ListEmpty } from '../components/ListFilters';\nimport { rangeTooLong } from '../components/DataList';");
  expect(m8(viaDl)).toEqual([]);
  const dl = noKit(OK_PAGE('/api/admin/x')) + "import { DataList } from '../components/DataList';\nexport const v = () => <DataList />;\n";
  expect(m8(dl)).toEqual([]);
  // #127 审查 🟡1c：只引用不调用 / 不当 JSX 标签用不算
  const refOnly = OK_PAGE('/api/admin/x').replace("export const kit = () => { useSpanState('k'); rangeTooLong({}); return <ListEmpty />; };", 'export const kit = [useSpanState, rangeTooLong, ListEmpty];');
  expect(m8(refOnly)).toEqual([expect.stringContaining('没用 useSpanState、rangeTooLong、ListEmpty')]);
  const dlRef = noKit(OK_PAGE('/api/admin/x')) + "import { DataList } from '../components/DataList';\nexport const v = DataList;\n";
  expect(m8(dlRef)).toEqual([expect.stringContaining('没用 useSpanState')]);
});

test('M8 #127 审查 🟡1a：网址顺着常量拼（const URL = 接口路径; api(`${URL}?${qs}`)）也算一次请求，要带 explicitSpanParams', () => {
  const viaConst = (withExplicit: boolean) => `import { explicitSpanParams } from '../components/ListFilters';\n${KIT_USE}const URL = '/api/admin/x';\nexport function load(f: any) {\n  const qs = new URLSearchParams();\n`
    + (withExplicit ? "  const sp = explicitSpanParams(f);\n  for (const k of ['span'] as const) { const v = sp[k]; if (v) qs.set(k, v); }\n" : "  qs.set('size', '20');\n")
    + "  return api(`${URL}?${qs.toString()}`);\n}\nexport function first(f: any) { const qs = new URLSearchParams(); const sp = explicitSpanParams(f); for (const k of ['span'] as const) { const v = sp[k]; if (v) qs.set(k, v); } return api(`/api/admin/x?${qs}`); }\n";
  expect(m8(viaConst(true))).toEqual([]);
  expect(m8(viaConst(false))).toEqual([expect.stringMatching(/^E0：pages\/p.tsx 第 1 处请求 \/api\/admin\/x 的网址没带上/)]);
  // 只请求路径本身（POST 新建那种，没有查询参数）不算列表请求
  expect(m8(OK_PAGE('/api/admin/x') + "export const post = () => api('/api/admin/x', { method: 'POST' });\n")).toEqual([]);
});

test('M8 #127 审查 🟡1d：测试里的"接口 + span=30d"要用在打桩的键或 expect 里；只写在注释、没用的常量里不算', () => {
  const page = OK_PAGE('/api/admin/x');
  const miss = expect.stringContaining('span=30d"的字面网址');
  expect(m8(page, {}, ['/api/admin/x'], "// '/api/admin/x?size=20&span=30d'\nconst U = '/api/admin/x?size=20&span=30d';\nconst f = loggedIn({ '/api/admin/x?size=20': () => 1 });\n")).toEqual([miss]);
  // 常量用了，但不是打桩的键也不在 expect 里（只当普通值传）：不算
  expect(m8(page, {}, ['/api/admin/x'], "const U = '/api/admin/x?size=20&span=30d';\nvoid U;\nconst f = loggedIn({ '/api/admin/x?size=20': () => U });\n")).toEqual([miss]);
  expect(m8(page, {}, ['/api/admin/x'], "loggedIn({ '/api/admin/x?size=20&span=30d': () => 1 });\n")).toEqual([]);
  expect(m8(page, {}, ['/api/admin/x'], "const U = '/api/admin/x?size=20&span=30d';\nloggedIn({ [U]: () => 1 });\n")).toEqual([]);
  expect(m8(page, {}, ['/api/admin/x'], "expect(urls()).toContain('/api/admin/x?size=20&span=30d');\n")).toEqual([]);
  expect(m8(page, {}, ['/api/admin/x'], "const U = '/api/admin/x?size=20&span=30d';\nexpect(calls[0]).toBe(U);\n")).toEqual([]);
});
