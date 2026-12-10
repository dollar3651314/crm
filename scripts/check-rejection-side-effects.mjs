#!/usr/bin/env node
// 机器检查：Java 测试里每一处"写操作被拒"之后，都要核对副作用（PR #12 测试审查 🟢1；同类第 2 次 → C165 ③ 改成机器检查）。
// 第 1 次：PR #10 审查"被拒的用例只断言了状态码"（写进了项目地图第 22 条做法、deploy/crm.test.mjs 有 node 版的机器检查）；
// 第 2 次：PR #12 RoleAdminTest 的 SUPER_ADMIN_ONLY、ROLE_INVALID 被拒后只核了状态，没核审计条数和对方的会话。
// PR #12 运维安全审查 🟢1 用 6 种写法骗过了第一版，这一版都认得出（反例在 .test.mjs）：
//   ① assertThat(true) + 名字带 audit 的变量 → 字面量断言不算核对，审计要在断言里查 audit_log；② status().is(409) → 认 is(4xx)；
//   ③ URL 放在变量里 → 解析变量，解析不出按员工 / 角色接口算（要核审计）；④ 没被调用的方法算进了前一个用例 → 按方法边界切；
//   ⑤ 辅助方法包一层 → 段里调用的同文件方法把方法体展开再看（空方法不算核对）；被拒写在辅助方法里也照样查；
//   ⑥ andReturn() 后 assertEquals(403, …getStatus()) → 认 getStatus() 和 4xx 数字。
//
// 规则（按每一处被拒判断，不按整条用例）：
//   ① "写操作被拒"= 写请求（postJson( 或 perform(post|put|delete|patch(）断言了 4xx（isForbidden() 这类、is(4xx)）或 jsonPath("$.code")；
//      或者一条断言里出现 getStatus() 和 4xx 数字（写请求在前面 andReturn()）；
//   ② 从它之后到"下一次成功的写请求"（同一条语句里有写请求和 isOk() / is(200)）或方法结尾，中间必须有一条断言（assertThat / assertEquals /
//      assertTrue / assertFalse），参数不能只是字面量；段里调用的 `Runnable 名字 = () -> {…}`（.run()）和同文件的方法，把内容展开算进去；
//   ③ 员工、角色的写接口（/api/admin/staff、/api/admin/roles；URL 是变量且解析不出时也算）被拒：这一段里还必须有一条断言查了 audit_log；
//   ④ 只读的 POST（/api/admin/auth/invite/check）不算写请求；
//   先去掉注释（认得出字符串、文本块、字符常量里的 // 和 /*）：注释里写的不算核对过。
// 用法：node scripts/check-rejection-side-effects.mjs [目录…]（默认扫 crm-app/src/test、mt-gateway/src/test）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const READ_ONLY_POST = /\/api\/admin\/auth\/invite\/check/;
const WRITE = /\bpostJson\(|\bperform\(\s*(?:[\w.]*\.)?(?:post|put|delete|patch)\(/;
const REJECT_EXPECT =
  /status\(\)\.(?:is4xxClientError|isBadRequest|isUnauthorized|isForbidden|isNotFound|isConflict|isGone|isUnprocessableEntity|isTooManyRequests)\(\)|status\(\)\.is\(\s*4\d\d\s*\)|jsonPath\(\s*"\$\.code"\s*\)/;
const REJECT_GETSTATUS = /getStatus\(\)[\s\S]*\b4\d\d\b|\b4\d\d\b[\s\S]*getStatus\(\)/;
const OK = /status\(\)\.isOk\(\)|status\(\)\.is\(\s*200\s*\)/;
const HIGH_RISK = /\/api\/admin\/(?:staff|roles)\b/;
const ASSERT = /\b(?:assertThat|assertEquals|assertTrue|assertFalse)\s*\(/;
const AUDIT_QUERY = /FROM\s+audit_log\b/i;

/** 去掉注释，保留字符串、文本块、字符常量原样（里面的 // 和 /* 不当注释） */
export function stripComments(src) {
  let out = '';
  for (let i = 0; i < src.length; ) {
    const c = src[i], n = src[i + 1];
    if (src.startsWith('"""', i)) {
      const j = src.indexOf('"""', i + 3);
      const e = j < 0 ? src.length : j + 3;
      out += src.slice(i, e);
      i = e;
    } else if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < src.length && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      out += src.slice(i, j + 1);
      i = j + 1;
    } else if (c === '/' && n === '/') {
      while (i < src.length && src[i] !== '\n') i++;
    } else if (c === '/' && n === '*') {
      const j = src.indexOf('*/', i + 2);
      i = j < 0 ? src.length : j + 2;
    } else {
      out += c;
      i++;
    }
  }
  return out;
}

/** 从 open（一个 "{" 的位置）找到配对的 "}"，跳过字符串、文本块、字符常量 */
function matchBrace(src, open) {
  let depth = 0;
  for (let i = open; i < src.length; i++) {
    const c = src[i];
    if (src.startsWith('"""', i)) {
      const j = src.indexOf('"""', i + 3);
      i = j < 0 ? src.length : j + 2;
    } else if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < src.length && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      i = j;
    } else if (c === '{') depth++;
    else if (c === '}' && --depth === 0) return i;
  }
  return src.length;
}

const HEADER = /(?:^|[;{}])\s*((?:@[\w.]+(?:\([^)]*\))?\s*)*)((?:(?:public|protected|private|static|final|synchronized)\s+)*)(?:<[^>]*>\s*)?([\w.<>\[\], ?]+?)\s+([\p{L}\p{N}_$]+)\s*\(([^()]*(?:\([^()]*\)[^()]*)*)\)\s*(?:throws\s+[\w., ]+)?\s*\{/gu;
const NOT_METHOD = new Set(['if', 'for', 'while', 'switch', 'catch', 'synchronized', 'return', 'new', 'else', 'try', 'do']);

/** 文件里的方法：[{ name, test, body }]（body 不含外层大括号；方法里的匿名类、lambda 留在 body 里） */
export function methods(src) {
  const s = stripComments(src);
  const out = [];
  HEADER.lastIndex = 0;
  let m;
  while ((m = HEADER.exec(s))) {
    const [, annos, , type, name] = m;
    if (NOT_METHOD.has(name) || NOT_METHOD.has(type.trim().split(/\s+/).pop()) || /\b(?:class|record|interface|enum)\b/.test(type)) continue;
    const open = m.index + m[0].length - 1;
    const close = matchBrace(s, open);
    out.push({ name, test: /@Test\b/.test(annos), body: s.slice(open + 1, close) });
    HEADER.lastIndex = close; // 方法里面不再找方法（lambda、匿名类算在这个方法里）
  }
  return out;
}

/** 把段里调用的 Runnable（名字.run()）和同文件方法（名字(…)）的内容展开，最多两层 */
function expand(seg, helpers, depth = 2) {
  let extra = '';
  for (const [name, body] of helpers) {
    const called = name.startsWith('run:') ? seg.includes(`${name.slice(4)}.run()`) : new RegExp(`(?<![\\w.])${name}\\s*\\(`, 'u').test(seg);
    if (called) extra += '\n' + (depth > 1 ? expand(body, helpers, depth - 1) : body);
  }
  return seg + extra;
}

/** 断言里只有字面量（assertThat(true)、assertTrue(1 == 1)）不算核对 */
function realAssertions(seg) {
  return seg
    .split(/;\s*/)
    .filter((st) => ASSERT.test(st))
    .filter((st) => {
      const arg = st.slice(st.search(ASSERT)).replace(/^\w+\s*\(/, '');
      return !/^\s*(?:true|false|null|-?\d+(?:\.\d+)?L?|"[^"]*")\s*(?:\)|,\s*(?:true|false|-?\d+L?|"[^"]*")\s*\))/.test(arg);
    });
}

/** 写请求的 URL：字面量就用字面量；是变量就在方法里找它的赋值；找不到返回 null（按员工 / 角色接口算） */
function urlOf(st, body) {
  const m = st.match(/\bpostJson\(\s*([^,]+),|\bperform\(\s*(?:[\w.]*\.)?(?:post|put|delete|patch)\(\s*([^,)]+)/);
  if (!m) return null;
  const arg = (m[1] ?? m[2]).trim();
  if (/^"/.test(arg)) return arg;
  const v = arg.match(/^([\p{L}\p{N}_$]+)$/u);
  if (!v) return /"/.test(arg) ? arg : null;
  const a = body.match(new RegExp(`\\b${v[1]}\\s*=\\s*([^;]+);`, 'u'));
  return a && /"/.test(a[1]) ? a[1] : null;
}

/** 一个 Java 测试文件里没核副作用的被拒写操作：[{ test, line, why }] */
export function uncheckedRejections(src) {
  const out = [];
  const all = methods(src);
  const fileHelpers = all.map((m) => [m.name, m.body]);
  for (const m of all) {
    const helpers = [
      ...[...m.body.matchAll(/Runnable\s+(\w+)\s*=\s*\(\)\s*->\s*\{([\s\S]*?)\n\s*\};/g)].map((h) => [`run:${h[1]}`, h[2]]),
      ...fileHelpers.filter(([n]) => n !== m.name),
    ];
    const stmts = m.body.split(/;\s*\n/);
    stmts.forEach((st, i) => {
      let write = st;
      if (WRITE.test(st)) {
        if (READ_ONLY_POST.test(st) || !REJECT_EXPECT.test(st)) return;
      } else if (ASSERT.test(st) && REJECT_GETSTATUS.test(st)) {
        // ⑥ 写请求在前面 andReturn()，这里才断言状态码
        const prev = stmts.slice(0, i).reverse().find((x) => WRITE.test(x));
        if (!prev || READ_ONLY_POST.test(prev)) return;
        write = prev;
      } else return;
      let seg = '';
      for (let j = i + 1; j < stmts.length; j++) {
        if (WRITE.test(stmts[j]) && OK.test(stmts[j])) break;
        seg += stmts[j] + ';\n';
      }
      const checks = realAssertions(expand(seg, helpers)).map((a) => expand(a, helpers));
      const url = urlOf(write, m.body);
      const line = st.trim().replace(/\s+/g, ' ').slice(0, 100);
      const where = { test: m.name, line };
      if (checks.length === 0) out.push({ ...where, why: '被拒之后、下一次成功的写请求之前没有断言核对副作用（字面量断言不算）' });
      else if ((url === null || HIGH_RISK.test(url)) && !checks.some((c) => AUDIT_QUERY.test(c))) {
        out.push({ ...where, why: url === null ? 'URL 是变量、看不出是什么接口，按员工、角色接口算：被拒后要有断言查 audit_log' : '员工、角色的写接口被拒后没有断言查 audit_log' });
      }
    });
  }
  return out;
}

function javaTests(dir) {
  const out = [];
  if (!existsSync(dir)) return out;
  for (const f of readdirSync(dir)) {
    const p = join(dir, f);
    if (statSync(p).isDirectory()) out.push(...javaTests(p));
    else if (p.endsWith('.java')) out.push(p);
  }
  return out;
}

export function scan(dirs) {
  const problems = [];
  for (const d of dirs) for (const f of javaTests(d)) for (const p of uncheckedRejections(readFileSync(f, 'utf8'))) problems.push({ file: f, ...p });
  return problems;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const root = join(fileURLToPath(import.meta.url), '..', '..');
  const dirs = process.argv.length > 2 ? process.argv.slice(2) : ['crm-app/src/test', 'mt-gateway/src/test'].map((d) => join(root, d));
  const problems = scan(dirs);
  for (const p of problems) console.error(`✗ ${relative(root, p.file)} ${p.test}：${p.why}\n    ${p.line}`);
  if (problems.length) {
    console.error(`\n${problems.length} 处被拒的写操作没核对副作用（做法：被拒后核对状态、会话、邮件、审计条数没变；见项目索引问题索引）`);
    process.exit(1);
  }
  console.log('被拒写操作的副作用检查通过');
}
