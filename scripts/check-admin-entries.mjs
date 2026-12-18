#!/usr/bin/env node
// 后台每个接口都要有页面入口（C165 ③：《后端有能力界面没入口》第 3 次——PR #17 挂起 / 解除挂起没按钮、PR #18 审计按对象筛没入口（第 2 次，
//   升成 M7 只管"查询参数"）、PR #43 撤销认证 / 重置驳回次数 / 清理证件资料后端都在、档案上没按钮（第 3 次，接口整个没人调，M7 管不到）。
//   这一版把 M7 的范围从"查询参数"扩到"接口"）。CI basic 跑：
//   node scripts/check-admin-entries.mjs --base-ref origin/staging
// 输入：
//   web/admin/src/config/adminEndpoints.json：/api/admin/** 全部接口（"方法 路径"），由后端 AdminEndpointsListedTest 用 Spring MVC 自己的映射核对一字不差，
//     这里信它（它少一条，后端测试红）；没有这个文件、一条都没有，直接报。
//   web/admin/src/config/adminEntryExempt.json：{ "exempt": { "方法 路径": "理由" } }——页面暂时不调、写明理由的接口。
//     规则：理由至少 10 个字；必须是清单里的接口；页面已经调了的要删掉（豁免只留真缺口）；和 --base-ref 上同一个文件比**只许删不许加**
//     （base 上没有这个文件就当第一次引入，只打印）；--base-ref 必须给，取不到这个 ref 直接失败。
//   web/admin/src 和 web/shell 下的 .ts / .tsx / .mts / .cts / .js / .jsx / .mjs / .cjs（跳过 *.test.*、*.d.ts、testsupport/、setupTests.*、node_modules）。
// 怎么算"页面调了这个接口"（用 TypeScript 编译器 API 读语法树和符号表，不用正则）：
//   ① 调用 api(网址, 正文?, 方法?) 或 fetch(网址, { method? })：把网址表达式静态算成若干种"形状"——字符串和模板字面量原样，${…} 里能算出来的常量代进去、
//      算不出来的当一个洞；标识符顺着声明找初始值（同一个符号，同名的别的变量不算）；调用本地函数 / 箭头函数取它 return 的表达式；三目两边都算；+ 拼起来。
//      方法：api 第三个参数是字符串字面量就是它，否则有第二个参数（不是 undefined）是 POST、没有是 GET；fetch 看第二个参数对象字面量的 method，没有是 GET。
//   ② 后台列表由 DataList 组件统一发请求（url 是页面传进去的函数，①算不到）：所以别处的字面量里出现 GET 接口的网址，也算这个 GET 接口被调了
//      （和 M7 同一个口径）。非 GET 接口只认 ①。
//   形状和路径的比对：从头比；路径里的 {变量} 对上一个洞或一段不含 / ? 的字；路径比完后面只能是结尾、? 或一个洞；ALL 方法（不写方法的映射）任何方法都算。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：接口没人调；只在注释、类型、测试文件、testsupport 里出现；用错方法（POST 接口只被 GET 网址提到、DELETE 用了 POST）；
//     同名的另一个变量；非 GET 接口的网址只是个字符串没被 api / fetch 用；路径只是前缀（/api/admin/customers 冒充 /api/admin/customers/assign）、
//     前面多一段（/x/api/admin/…）；豁免加一条、改一条的键、理由太短、豁免了不存在的接口、豁免了已经调了的接口；清单文件缺失或为空；没给 --base-ref。
//   拦不了（只能靠审查）：调用写在页面永远走不到的地方（死代码、永远为假的条件、没被 import 的文件）；按钮存在但没给有权限的人显示；
//     GET 接口的网址写成字面量却没真发出去（②的口径）；网址整段来自后端返回或用户输入（算不出形状就当没调，只会多报）；
//     动态拼出的函数名（window['ap' + 'i']）；在页面文件里自己定义一个 function api(){}（或同名的箭头函数）再调用它冒充发请求——这里只认名字叫 api / fetch 的调用，
//     不核对它是不是 src/api 里那个真发请求的函数。
// 用法：node scripts/check-admin-entries.mjs --base-ref origin/staging（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const MANIFEST = 'web/admin/src/config/adminEndpoints.json';
export const EXEMPT = 'web/admin/src/config/adminEntryExempt.json';
export const SRC_DIRS = ['web/admin/src', 'web/shell'];
const EXTS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'];
const HOLE = '\0';
const MAX_SHAPES = 64;
export const REASON_MIN = 10;

function scriptKind(name) {
  if (name.endsWith('.tsx')) return ts.ScriptKind.TSX;
  if (name.endsWith('.jsx')) return ts.ScriptKind.JSX;
  if (name.endsWith('.js') || name.endsWith('.mjs') || name.endsWith('.cjs')) return ts.ScriptKind.JS;
  return ts.ScriptKind.TS;
}

/** 内存里的源码 → 程序（只为了符号表：不读类型库、不解析 import） */
function program(files) {
  const PREFIX = '/entries/';
  const key = (fn) => (fn.startsWith(PREFIX) ? fn.slice(PREFIX.length) : null);
  const host = ts.createCompilerHost({}, true);
  host.getSourceFile = (fn, lv) => {
    const k = key(fn);
    if (k === null || !(k in files)) return undefined;
    return ts.createSourceFile(fn, files[k], lv, true, scriptKind(k));
  };
  host.fileExists = (fn) => {
    const k = key(fn);
    return k !== null && k in files;
  };
  host.readFile = (fn) => {
    const k = key(fn);
    return k === null ? undefined : files[k];
  };
  const prog = ts.createProgram(Object.keys(files).map((f) => PREFIX + f), { noLib: true, noResolve: true, allowJs: true, jsx: ts.JsxEmit.Preserve, types: [] }, host);
  return { prog, nameOf: (sf) => sf.fileName.slice(PREFIX.length) };
}

const unwrap = (e) => {
  let x = e;
  while (x && (ts.isAsExpression(x) || ts.isParenthesizedExpression(x) || ts.isNonNullExpression(x) || ts.isTypeAssertionExpression?.(x) || ts.isSatisfiesExpression?.(x))) x = x.expression;
  return x;
};

/** 两组形状两两拼接（有上限） */
function concat(a, b) {
  const out = [];
  for (const x of a) for (const y of b) if (out.length < MAX_SHAPES) out.push(x + y);
  return out;
}

/** 网址表达式 → 形状（字符串，洞 = \0） */
function shapes(expr, ctx, depth = 0) {
  const checker = ctx.checker;
  const e = unwrap(expr);
  if (!e || depth > 8) return [HOLE];
  if (ts.isStringLiteral(e) || ts.isNoSubstitutionTemplateLiteral(e)) return [e.text];
  if (ts.isTemplateExpression(e)) {
    let acc = [e.head.text];
    for (const s of e.templateSpans) {
      const inner = shapes(s.expression, ctx, depth + 1);
      acc = concat(acc, inner);
      acc = acc.map((x) => x + s.literal.text);
    }
    return acc;
  }
  if (ts.isBinaryExpression(e) && e.operatorToken.kind === ts.SyntaxKind.PlusToken) {
    return concat(shapes(e.left, ctx, depth + 1), shapes(e.right, ctx, depth + 1));
  }
  if (ts.isConditionalExpression(e)) return [...shapes(e.whenTrue, ctx, depth + 1), ...shapes(e.whenFalse, ctx, depth + 1)].slice(0, MAX_SHAPES);
  if (ts.isIdentifier(e)) {
    const d = declOf(e, checker);
    if (d && ts.isVariableDeclaration(d) && d.initializer && ts.isVariableDeclarationList(d.parent) && d.parent.flags & ts.NodeFlags.Const) {
      const init = unwrap(d.initializer);
      if (!(ts.isArrowFunction(init) || ts.isFunctionExpression(init))) return shapes(init, ctx, depth + 1);
    }
    // 函数参数：顺着这个函数的每一处调用取对应位置的实参（act('claim', …) 里的 'claim'）；没传就用默认值
    if (d && ts.isParameter(d) && ts.isFunctionLike(d.parent)) {
      const fn = d.parent;
      const idx = fn.parameters.indexOf(d);
      const nameNode = ts.isFunctionDeclaration(fn) ? fn.name : fn.parent && ts.isVariableDeclaration(fn.parent) ? fn.parent.name : null;
      const fsym = nameNode && ts.isIdentifier(nameNode) ? checker.getSymbolAtLocation(nameNode) : null;
      if (!fsym) return [HOLE];
      const outs = [];
      for (const c of ctx.allCalls) {
        const callee = unwrap(c.expression);
        if (!ts.isIdentifier(callee) || symOf(callee, checker) !== fsym) continue;
        const a = c.arguments[idx];
        if (a) outs.push(...shapes(a, ctx, depth + 1));
        else if (d.initializer) outs.push(...shapes(d.initializer, ctx, depth + 1));
        else outs.push(HOLE);
      }
      return outs.length ? outs.slice(0, MAX_SHAPES) : [HOLE];
    }
    return [HOLE];
  }
  if (ts.isCallExpression(e) && ts.isIdentifier(unwrap(e.expression))) {
    const d = declOf(unwrap(e.expression), checker);
    const fn = d && ts.isVariableDeclaration(d) ? unwrap(d.initializer) : d;
    if (fn && (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn) || ts.isFunctionDeclaration(fn))) {
      if (fn.body && !ts.isBlock(fn.body)) return shapes(fn.body, ctx, depth + 1);
      const outs = [];
      const visit = (n) => {
        if (n !== fn && (ts.isFunctionLike(n) || ts.isClassLike(n))) return;
        if (ts.isReturnStatement(n) && n.expression) outs.push(...shapes(n.expression, ctx, depth + 1));
        ts.forEachChild(n, visit);
      };
      if (fn.body) visit(fn.body);
      return outs.length ? outs.slice(0, MAX_SHAPES) : [HOLE];
    }
  }
  return [HOLE];
}

function symOf(id, checker) {
  let s = checker.getSymbolAtLocation(id);
  if (s && s.flags & ts.SymbolFlags.Alias) s = checker.getAliasedSymbol(s);
  return s;
}

function declOf(id, checker) {
  const s = symOf(id, checker);
  return s?.valueDeclaration ?? s?.declarations?.[0];
}

/** 调用的方法：api(网址, 正文?, 方法?) / fetch(网址, { method? }) */
function methodOf(call, kind) {
  if (kind === 'api') {
    const m = unwrap(call.arguments[2]);
    if (m && (ts.isStringLiteral(m) || ts.isNoSubstitutionTemplateLiteral(m))) return m.text.toUpperCase();
    if (m) return null;
    const body = unwrap(call.arguments[1]);
    if (!body || (ts.isIdentifier(body) && body.text === 'undefined')) return 'GET';
    return 'POST';
  }
  const o = unwrap(call.arguments[1]);
  if (!o) return 'GET';
  if (!ts.isObjectLiteralExpression(o)) return null;
  for (const p of o.properties) {
    if (ts.isSpreadAssignment(p)) return null;
    const k = p.name && (ts.isIdentifier(p.name) || ts.isStringLiteral(p.name)) ? p.name.text : null;
    if (k !== 'method') continue;
    if (!ts.isPropertyAssignment(p)) return null;
    const v = unwrap(p.initializer);
    return v && (ts.isStringLiteral(v) || ts.isNoSubstitutionTemplateLiteral(v)) ? v.text.toUpperCase() : null;
  }
  return 'GET';
}

/** 网址形状对不对得上路径（见文件头） */
export function shapeMatches(path, shape) {
  const segs = path.split('/');
  let i = 0;
  for (let k = 0; k < segs.length; k++) {
    if (k > 0) {
      if (shape[i] !== '/') return false;
      i++;
    }
    const seg = segs[k];
    if (seg.startsWith('{') && seg.endsWith('}')) {
      if (shape[i] === HOLE) {
        i++;
        continue;
      }
      const start = i;
      while (i < shape.length && shape[i] !== '/' && shape[i] !== '?' && shape[i] !== HOLE) i++;
      if (i === start) return false;
    } else {
      if (!shape.startsWith(seg, i)) return false;
      i += seg.length;
    }
  }
  return i === shape.length || shape[i] === '?' || (shape[i] === HOLE && i === shape.length - 1) || (shape[i] === HOLE && shape[i + 1] === '?');
}

/** 前端源码 → { calls: [{ method, shapes, file, line }], literals: [{ shapes, file }] } */
export function usages(files) {
  const { prog, nameOf } = program(files);
  const checker = prog.getTypeChecker();
  const calls = [];
  const literals = [];
  const allCalls = [];
  for (const sf of prog.getSourceFiles()) {
    const collect = (n) => {
      if (ts.isCallExpression(n)) allCalls.push(n);
      ts.forEachChild(n, collect);
    };
    collect(sf);
  }
  const ctx = { checker, allCalls };
  for (const sf of prog.getSourceFiles()) {
    const file = nameOf(sf);
    const diags = sf.parseDiagnostics ?? [];
    if (diags.length) {
      calls.push({ error: `${file}：解析不了（${ts.flattenDiagnosticMessageText(diags[0].messageText, ' ')}），这里不按容错树猜` });
      continue;
    }
    const visit = (n) => {
      if (ts.isCallExpression(n)) {
        const c = unwrap(n.expression);
        const kind = ts.isIdentifier(c) && (c.text === 'api' || c.text === 'fetch') ? c.text : null;
        if (kind && n.arguments[0]) calls.push({ method: methodOf(n, kind), shapes: shapes(n.arguments[0], ctx), file, line: sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1 });
      }
      if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n) || ts.isTemplateExpression(n)) {
        // 外层还是模板的，只按最外层算一次
        if (!(n.parent && ts.isTemplateSpan(n.parent))) literals.push({ shapes: shapes(n, ctx), file });
      }
      ts.forEachChild(n, visit);
    };
    visit(sf);
  }
  return { calls, literals };
}

/** 清单 + 豁免 + 前端源码 → 问题 */
export function problems(endpoints, exempt, files) {
  const bad = [];
  if (!Array.isArray(endpoints) || endpoints.length === 0) return [`${MANIFEST} 里一条接口都没有（后端 AdminEndpointsListedTest 生成）`];
  const { calls, literals } = usages(files);
  for (const c of calls) if (c.error) bad.push(c.error);
  const used = new Set();
  for (const ep of endpoints) {
    const sp = ep.indexOf(' ');
    const method = ep.slice(0, sp);
    const path = ep.slice(sp + 1);
    const byCall = calls.some((c) => !c.error && (method === 'ALL' || c.method === method) && c.shapes.some((s) => shapeMatches(path, s)));
    const byLiteral = (method === 'GET' || method === 'ALL') && literals.some((l) => l.shapes.some((s) => shapeMatches(path, s)));
    if (byCall || byLiteral) used.add(ep);
  }
  for (const ep of endpoints) {
    if (used.has(ep)) {
      if (Object.prototype.hasOwnProperty.call(exempt, ep)) bad.push(`豁免里的 ${ep} 页面已经调了，删掉这条豁免`);
      continue;
    }
    if (!Object.prototype.hasOwnProperty.call(exempt, ep)) bad.push(`${ep}：后台前端没有页面调这个接口——给页面加上入口（按钮、筛选、链接），或者删掉接口；实在要留，登记进 ${EXEMPT} 写明理由（只许删不许加，加要报 Amos）`);
  }
  for (const [k, why] of Object.entries(exempt)) {
    if (!endpoints.includes(k)) bad.push(`豁免里的 ${k} 不在接口清单里（删掉这条）`);
    if (typeof why !== 'string' || [...why.trim()].length < REASON_MIN) bad.push(`豁免里的 ${k} 理由不到 ${REASON_MIN} 个字`);
  }
  return bad;
}

/** 豁免只许删不许加：head 的键要是 base 的子集 */
export function shrinkOnly(head, base) {
  if (base === null) return [];
  return Object.keys(head).filter((k) => !Object.prototype.hasOwnProperty.call(base, k)).map((k) => `豁免多了一条 ${k}（和 base 比只许删不许加；要加先报 Amos）`);
}

function walk(dir, acc) {
  if (!existsSync(dir)) return acc;
  for (const e of readdirSync(dir)) {
    if (e === 'node_modules' || e === 'testsupport') continue;
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, acc);
    else if (EXTS.some((x) => e.endsWith(x)) && !e.includes('.test.') && !e.endsWith('.d.ts') && !e.startsWith('setupTests.')) acc.push(p);
  }
  return acc;
}

function readJson(path, what) {
  try {
    return { v: JSON.parse(readFileSync(path, 'utf8')) };
  } catch (e) {
    return { error: `读不了${what} ${relative(ROOT, path)}（${e.message}）` };
  }
}

export function checkRepo(baseRef, root = ROOT) {
  if (!baseRef) return ['要给 --base-ref（和哪个分支上的豁免比"只许删不许加"）'];
  const m = readJson(join(root, MANIFEST), '接口清单');
  if (m.error) return [m.error];
  const x = readJson(join(root, EXEMPT), '豁免');
  if (x.error) return [x.error];
  const exempt = x.v.exempt ?? {};
  if (typeof exempt !== 'object' || Array.isArray(exempt)) return [`${EXEMPT} 的 exempt 要是 { "方法 路径": "理由" }`];
  const files = {};
  for (const d of SRC_DIRS) for (const f of walk(join(root, d), [])) files[relative(root, f)] = readFileSync(f, 'utf8');
  const bad = problems(m.v.endpoints, exempt, files);
  let base = null;
  try {
    execFileSync('git', ['rev-parse', '--verify', `${baseRef}^{commit}`], { cwd: root, stdio: 'pipe' });
  } catch {
    return [...bad, `取不到 ${baseRef}（先 git fetch）`];
  }
  try {
    base = JSON.parse(execFileSync('git', ['show', `${baseRef}:${EXEMPT}`], { cwd: root, stdio: 'pipe' }).toString()).exempt ?? {};
  } catch {
    console.log(`${baseRef} 上还没有 ${EXEMPT}，当第一次引入（${Object.keys(exempt).length} 条）`);
  }
  return [...bad, ...shrinkOnly(exempt, base)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const i = process.argv.indexOf('--base-ref');
  const problemsFound = checkRepo(i > 0 ? process.argv[i + 1] : null);
  if (problemsFound.length) {
    console.error(`后台接口要有页面入口，${problemsFound.length} 处：\n  ${problemsFound.join('\n  ')}`);
    process.exit(1);
  }
  console.log('后台每个接口都有页面调用，或在豁免表里写了理由（豁免没有变多）');
}
