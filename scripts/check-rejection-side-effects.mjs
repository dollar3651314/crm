#!/usr/bin/env node
// 机器检查：Java 测试里每一处"写操作被拒"之后，都要核对副作用（PR #12 测试审查 🟢1；同类第 2 次 → C165 ③ 改成机器检查）。
// 第 1 次：PR #10 审查"被拒的用例只断言了状态码"（写进了项目地图第 22 条做法、deploy/crm.test.mjs 有 node 版的机器检查）；
// 第 2 次：PR #12 RoleAdminTest 的 SUPER_ADMIN_ONLY、ROLE_INVALID 被拒后只核了状态，没核审计条数和对方的会话。
// PR #12 运维安全审查 🟢1 用 6 种写法骗过了第一版，这一版都认得出（反例在 .test.mjs）：
//   ① assertThat(true) + 名字带 audit 的变量 → 字面量断言不算核对，审计要在断言里查 audit_log；② status().is(409) → 认 is(4xx)；
//   ③ URL 放在变量里 → 解析变量，解析不出按员工 / 角色接口算（要核审计）；④ 没被调用的方法算进了前一个用例 → 按方法边界切；
//   ⑤ 辅助方法包一层 → 段里调用的同文件方法把方法体展开再看（空方法不算核对）；被拒写在辅助方法里也照样查；
//   ⑥ andReturn() 后 assertEquals(403, …getStatus()) → 认 getStatus() 和 4xx 数字。
// PR #13 测试审查 🟡2 又找出 7 种，这一版认得出其中 5 种（反例在 .test.mjs）：
//   B 状态码断言写在 lambda 里（andExpect(r -> …403…)）→ 写请求语句里出现 4xx 数字也算被拒；
//   C assertEquals(FORBIDDEN, …getStatus()) → 认 HttpStatus 的 4xx 常量名；
//   D perform(request(HttpMethod.POST, url))、perform(multipart(url)) → 也算写请求；
//   F isMethodNotAllowed() 这类 → 除了成功的几个（isOk / isCreated / isNoContent / is2xxSuccessful），status().isXxx() 都算被拒；
//   审计：断言里查 audit_log 还不够，要 isEqualTo(被拒之前读的值)，那个值要在被拒之前用同一条 SQL（或同一个辅助方法）读出来；
//     恒真断言（例如 A：isGreaterThanOrEqualTo(0)）因此不算核对过审计。
// PR #13 运维安全审查 🟢3 ①②：请求对象放在变量里（var req = post(url)…; perform(req)）、status().is(变量) 也认：
//   变量在方法里赋值成写请求（post/put/delete/patch/multipart、request(HttpMethod.写)）才算写请求，赋值成 get 之类不算，找不到赋值（参数等）按写请求算；
//   is(变量) 找变量的赋值，是 4xx（数字或 HttpStatus 常量名）算被拒、2xx 算成功，找不到赋值按被拒算（宁可多查）。
// PR #14 测试审查 🟢4 又找出 is(变量) 的 3 种漏法，这一版认得出（反例在 .test.mjs）：
//   ① int code = strict ? 200 : 403; → 赋值里同时有 2xx 和 4xx 按被拒算；② 前面有 boolean b = code == 200; → 比较 == 不算赋值；
//   ③ 前面有 r.code = 200; → 字段赋值不算；只认声明式赋值（int / Integer / var / final 类型 / HttpStatus… 名字 = …）。
// PR #17 运维安全审查 🟡3 又找出 4 种，这一版都认得出（反例在 .test.mjs）：
//   ① 包两层（post2(url) 里调 post(url)）→ 包了写请求的辅助方法一直往外找；② ③ support.post(…)、ApprovalTestSupport.post(…)、this.post(…) → 名字前允许"对象名."；
//   ④ 网址拆成几段字符串拼 → 先拼相邻字面量，拼完不是一个纯字面量（中间夹变量、方法调用）按员工、角色、审批接口算。
// **检查不到的（刻意绕过，只能靠审查）**：
//   A 非审计的副作用用恒真断言核（assertThat(n()).isGreaterThanOrEqualTo(0)）——断言"有没有意义"脚本判断不了；
//   E 同文件辅助方法里 if (false) { assertThat(…) } 这种永远不执行的断言——不做控制流分析；
//   审计"没变"用恒真的写法核（例如被拒前后都读同一个变量：long a = n(); … assertThat(a).isEqualTo(a)），断言里读的和之前读的是不是同一时刻分不出；
//   请求对象在别的目录的类里构造，或经过两层以上的变量传递；包写请求的辅助方法只认同文件、同目录的（几层都认，PR #17 运维安全审查 🟡3 ①），
//   网址只看辅助方法的第一个参数；status().is(…) 的参数是表达式或方法调用（只认变量名和数字）；
//   is(变量) 的变量先声明后再赋值（int code; … code = 200;）、声明了多次（只看第一次声明）——找不到声明按被拒算，多次声明只能靠审查；
//   assertThrows / try-catch 里断言的拒绝（不走 MockMvc 状态码的写法）；Java 以外的测试（前端、e2e 各有各的约定）。
//
// 规则（按每一处被拒判断，不按整条用例）：
//   ① "写操作被拒"= 写请求（postJson( 或 perform(post|put|delete|patch(）断言了 4xx（isForbidden() 这类、is(4xx)）或 jsonPath("$.code")；
//      或者一条断言里出现 getStatus() 和 4xx 数字（写请求在前面 andReturn()）；
//   ② 从它之后到"下一次成功的写请求"（同一条语句里有写请求和 isOk() / is(200)）或方法结尾，中间必须有一条断言（assertThat / assertEquals /
//      assertTrue / assertFalse），参数不能只是字面量；段里调用的 `Runnable 名字 = () -> {…}`（.run()）和同文件的方法，把内容展开算进去；
//   ③ 员工、角色、审批、通知模板的写接口（/api/admin/staff、/api/admin/roles、/api/admin/approvals（PR #17 测试审查 🟢2）、/api/admin/mail-templates（第 1 批 D3b，改模板是高危操作）、/api/admin/kyc、
//      /api/admin/alert-recipients（第 1 批 D4-c，改提醒收件人是高危操作）、/api/admin/funds（第 3 批 B3-5 派工前登记：资金单人工标完成 / 标失败 ZJ-04 ★，
//      以后资金管理的写接口都在这下面；第 4 批出金、调账、付款状态不明退回钱包也在这下面）、/api/admin/risk（第 4 批 B4-2 派工前登记：风控加 / 解除限制出金 FK-01 高危）、/api/admin/rebate（第 5 批 B5-1 派工前登记：返佣方案保存 / 提交复核 / 应用到 IB / 链路额度，FY-01～FY-04，改佣金口径是高危操作；以后返佣的写接口都在这下面）；URL 是变量且解析不出时也算）被拒：
//      这一段里还必须有一条断言查了 audit_log；同目录支撑类里包一层的写请求（ApprovalTestSupport.post(url, who, body)）也算写请求，
//      同目录别的文件里的辅助方法（audits(id) 这类）也展开；
//   ③b 通知模板的写接口（PR #19 运维安全审查 🟡4）：写请求语句或它调用的辅助方法里（字符串常量换成字面量后）出现 /api/admin/mail-templates，
//      被拒后除了审计，还要有一条断言查 notify_template 或 mail_outbox 并 isEqualTo(被拒之前用同一条 SQL 读的值)（规则和审计一样）；
//   ④ 只读的 POST（/api/admin/auth/invite/check）不算写请求；
//   先去掉注释（认得出字符串、文本块、字符常量里的 // 和 /*）：注释里写的不算核对过。
// 用法：node scripts/check-rejection-side-effects.mjs [目录…]（默认扫 crm-app/src/test、mt-gateway/src/test）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const READ_ONLY_POST = /\/api\/admin\/auth\/invite\/check/;
const WRITE = /\bpostJson\(|\bperform\(\s*(?:[\w.]*\.)?(?:(?:post|put|delete|patch|multipart)\(|request\(\s*(?:[\w.]*\.)?HttpMethod\.(?:POST|PUT|DELETE|PATCH)\b)/;
const REJECT_EXPECT =
  /status\(\)\.(?:is4xxClientError|isBadRequest|isUnauthorized|isForbidden|isNotFound|isConflict|isGone|isUnprocessableEntity|isTooManyRequests)\(\)|status\(\)\.is\(\s*4\d\d\s*\)|jsonPath\(\s*"\$\.code"\s*\)/;
/** 4xx：数字或 HttpStatus 的常量名 */
const STATUS_4XX = /\b4\d\d\b|\b(?:BAD_REQUEST|UNAUTHORIZED|PAYMENT_REQUIRED|FORBIDDEN|NOT_FOUND|METHOD_NOT_ALLOWED|NOT_ACCEPTABLE|REQUEST_TIMEOUT|CONFLICT|GONE|LENGTH_REQUIRED|PRECONDITION_FAILED|PAYLOAD_TOO_LARGE|CONTENT_TOO_LARGE|URI_TOO_LONG|UNSUPPORTED_MEDIA_TYPE|UNPROCESSABLE_ENTITY|UNPROCESSABLE_CONTENT|LOCKED|PRECONDITION_REQUIRED|TOO_MANY_REQUESTS)\b/;
const REJECT_GETSTATUS = new RegExp(`getStatus\\(\\)[\\s\\S]*(?:${STATUS_4XX.source})|(?:${STATUS_4XX.source})[\\s\\S]*getStatus\\(\\)`);
const OK = /status\(\)\.(?:isOk|isCreated|isNoContent|isAccepted|is2xxSuccessful)\(\)|status\(\)\.is\(\s*20\d\s*\)/;
/** status().isXxx()：除了成功的几个，都算被拒（F：isMethodNotAllowed() 这类） */
const STATUS_IS_OTHER = /status\(\)\.is(?!Ok\(|Created\(|NoContent\(|Accepted\(|2xxSuccessful\(|\()\w+\(\)/;
/** 写请求语句是不是"被拒"：认得的 4xx 断言；或者不是成功断言、但语句里有 4xx 数字 / 常量名（B：断言写在 lambda 里）、其他 isXxx() */
const rejectedPlain = (st) => REJECT_EXPECT.test(st) || STATUS_IS_OTHER.test(st) || (!OK.test(st) && STATUS_4XX.test(st.replace(/"[^"]*"/g, '""')));
/** 写请求语句里 status().is(变量)：在方法里找赋值。'reject' / 'ok' / null（没有这种写法） */
function statusVar(st, body) {
  const m = st.match(/status\(\)\.is\(\s*([\p{L}_$][\p{L}\p{N}_$]*)\s*\)/u);
  if (!m) return null;
  // 只认声明式赋值（int / Integer / var / final 类型 / HttpStatus… 名字 = …），不认比较 ==、不认字段赋值 r.code = …（PR #14 测试审查 🟢4）
  const a = body.match(new RegExp(`(?:\\b(?:int|Integer|var|HttpStatus\\w*)|\\bfinal\\s+[\\w.<>]+)\\s+${m[1]}\\s*=(?!=)\\s*([^;]+);`, 'u'));
  if (!a) return 'reject';
  // 同一个赋值里有 4xx（例如 strict ? 200 : 403）就按被拒算，宁可多查
  if (STATUS_4XX.test(a[1])) return 'reject';
  if (/\b20\d\b|\b(?:OK|CREATED|NO_CONTENT|ACCEPTED)\b/.test(a[1])) return 'ok';
  return 'reject';
}
const rejected = (st, body = '') => rejectedPlain(st) || statusVar(st, body) === 'reject';
const isOk = (st, body = '') => OK.test(st) || statusVar(st, body) === 'ok';
/** perform(变量)：变量在方法里赋值成写请求（或找不到赋值）才算写请求 */
const PERFORM_VAR = /\bperform\(\s*([\p{L}_$][\p{L}\p{N}_$]*)\s*\)/u;
const WRITE_BUILDER = /^\s*(?:[\w.]*\.)?(?:(?:post|put|delete|patch|multipart)\(|request\(\s*(?:[\w.]*\.)?HttpMethod\.(?:POST|PUT|DELETE|PATCH)\b)/;
function writeVar(st, body) {
  const m = st.match(PERFORM_VAR);
  if (!m) return null;
  const a = body.match(new RegExp(`\\b${m[1]}\\s*=\\s*([^;]+);`, 'u'));
  if (!a) return { name: m[1], init: null };
  return WRITE_BUILDER.test(a[1]) ? { name: m[1], init: a[1] } : null;
}
/**
 * 包一层的写请求（PR #17 测试审查 🟢2）：同目录（同一个包，测试一般继承那里的支撑类）里方法体是写请求的辅助方法，
 * 例如 ApprovalTestSupport.post(path, who, body) → postJson(…)；调用它（第一个参数是 URL）也算写请求。
 * writeHelpers 是这些方法名拼成的正则（没有时为 null）。
 */
const helperWrite = (st, writeHelpers) => !!writeHelpers && writeHelpers.test(st);
/** 调用某个方法：名字前可以带 this. / 对象名. / 类名.（PR #17 运维安全审查 🟡3 ②③：support.post(…)、this.post(…)） */
const callRe = (names) => new RegExp(`(?<![\\p{L}\\p{N}_$.])(?:[\\p{L}_$][\\p{L}\\p{N}_$]*\\s*\\.\\s*)*(?:${names})\\s*\\(`, 'u');
const isWrite = (st, body = '', writeHelpers = null) => WRITE.test(st) || writeVar(st, body) !== null || helperWrite(st, writeHelpers);
const HIGH_RISK = /\/api\/admin\/(?:staff|roles|approvals|mail-templates|kyc|alert-recipients|funds|risk|rebate)\b/;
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
    const called = name.startsWith('run:') ? seg.includes(`${name.slice(4)}.run()`) : callRe(name).test(seg);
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
function urlOf(st, body, writeHelpers = null) {
  if (!WRITE.test(st) && !writeVar(st, body) && helperWrite(st, writeHelpers)) {
    // 包一层的写请求：URL 是辅助方法的第一个参数
    const h = st.match(new RegExp(writeHelpers.source + '\\s*([^,)]+)', 'u'));
    return pureLiteral(h ? h[1] : '');
  }
  const wv = WRITE.test(st) ? null : writeVar(st, body);
  if (wv) {
    // perform(变量)：URL 在变量的赋值里；找不到赋值按员工 / 角色接口算
    if (!wv.init) return null;
    st = 'perform(' + wv.init + ')';
  }
  const m = st.match(/\bpostJson\(\s*([^,]+),|\bperform\(\s*(?:[\w.]*\.)?(?:post|put|delete|patch|multipart)\(\s*([^,)]+)|\brequest\(\s*(?:[\w.]*\.)?HttpMethod\.\w+\s*,\s*([^,)]+)/);
  if (!m) return null;
  const arg = (m[1] ?? m[2] ?? m[3]).trim();
  const v = arg.match(/^([\p{L}\p{N}_$]+)$/u);
  if (!v) return pureLiteral(arg);
  const a = body.match(new RegExp(`\\b${v[1]}\\s*=\\s*([^;]+);`, 'u'));
  return a ? pureLiteral(a[1]) : null;
}

/**
 * 网址参数：先把相邻的字符串字面量拼起来（"/api/admin/" + "approvals/" → "/api/admin/approvals/"），拼完是一个纯字面量才算认出来；
 * 中间夹了变量、方法调用（"/api/admin/" + kind + "/x"）返回 null，按员工、角色、审批接口算（PR #17 运维安全审查 🟡3 ④）
 */
function pureLiteral(arg) {
  const j = String(arg).trim().replace(/"\s*\+\s*"/g, '');
  return /^"[^"]*"$/.test(j) ? j : null;
}

/** 一段代码里第一条查 table（默认 audit_log）的 SQL（去掉空白差异），没有回 null */
function auditSql(code, table = 'audit_log') {
  const m = code.match(new RegExp(`"([^"]*\\bFROM\\s+${table}\\b[^"]*)"`, 'i'));
  return m ? m[1].replace(/\s+/g, ' ').trim() : null;
}

/** 通知模板接口（PR #19 运维安全审查 🟡4）：被拒后除了审计，还要核模板版本（notify_template）或发件箱（mail_outbox）的条数没变 */
const MAIL_TEMPLATES = /\/api\/admin\/mail-templates\b/;
const MAIL_TEMPLATE_TABLES = ['notify_template', 'mail_outbox'];

/** 文件里的字符串常量（static final String URL = "…";）：名字 → 字面量 */
function stringConstants(src) {
  return [...src.matchAll(/\bstatic\s+final\s+String\s+([\p{L}_$][\p{L}\p{N}_$]*)\s*=\s*("[^"\n]*")\s*;/gu)].map((m) => [m[1], m[2]]);
}

/** 这次写请求是不是通知模板接口：写请求语句和它调用的辅助方法（展开后）里，把字符串常量换成字面量，出现 /api/admin/mail-templates 就算 */
function hitsMailTemplates(write, helpers, consts) {
  let t = expand(write, helpers);
  for (const [n, lit] of consts) t = t.replace(new RegExp(`(?<![\\p{L}\\p{N}_$.])${n}(?![\\p{L}\\p{N}_$])`, 'gu'), lit);
  return MAIL_TEMPLATES.test(t);
}

/**
 * 审计没变的断言：断言（展开辅助方法后）查了 audit_log，并且 isEqualTo(变量) 或 isEqualTo(变量 + 常数)，这个变量在被拒之前赋值、赋值也查 audit_log、SQL 一样。
 * 例：long audits = count("SELECT COUNT(*) FROM audit_log"); … 被拒 … assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
 */
function auditUnchanged(check, before, helpers, table = 'audit_log') {
  const sql = auditSql(check, table);
  // isEqualTo(之前) 或 isEqualTo(之前 + N)（越权被拒会多记一条"越权访问"）
  const v = check.match(/\.isEqualTo\(\s*([\p{L}\p{N}_$]+)\s*(?:\+\s*\d+L?\s*)?\)/u);
  if (!sql || !v) return false;
  for (const st of [...before].reverse()) {
    const a = st.match(new RegExp(`(?:^|[\\s;{(])${v[1]}\\s*=\\s*([\\s\\S]+)$`, 'u'));
    if (a) return auditSql(expand(a[1], helpers), table) === sql;
  }
  return false;
}

/** 一个 Java 测试文件里没核副作用的被拒写操作：[{ test, line, why }] */
export function uncheckedRejections(src, pkgHelpers = []) {
  const out = [];
  const consts = stringConstants(src);
  const all = methods(src);
  const own = new Set(all.map((m) => m.name));
  // 同目录别的文件里的方法也能展开（本文件的同名方法优先）：审计、状态的辅助方法常写在支撑类里
  const fileHelpers = [...all.map((m) => [m.name, m.body]), ...pkgHelpers.filter(([n]) => !own.has(n))];
  // 包了写请求的辅助方法；包两层的（post2(url) 里调 post(url)）也算，一直找到不再变（PR #17 运维安全审查 🟡3 ①）
  const candidates = fileHelpers.filter(([n]) => !all.some((m) => m.test && m.name === n));
  const writeNames = [...new Set(candidates.filter(([, b]) => WRITE.test(b)).map(([n]) => n))];
  for (let grew = true; grew; ) {
    grew = false;
    const re = writeNames.length ? callRe(writeNames.join('|')) : null;
    for (const [n, b] of candidates) {
      if (re && !writeNames.includes(n) && re.test(b)) {
        writeNames.push(n);
        grew = true;
      }
    }
  }
  const writeHelpers = writeNames.length ? callRe(writeNames.join('|')) : null;
  for (const m of all) {
    const helpers = [
      ...[...m.body.matchAll(/Runnable\s+(\w+)\s*=\s*\(\)\s*->\s*\{([\s\S]*?)\n\s*\};/g)].map((h) => [`run:${h[1]}`, h[2]]),
      ...fileHelpers.filter(([n]) => n !== m.name),
    ];
    const stmts = m.body.split(/;\s*\n/);
    stmts.forEach((st, i) => {
      let write = st;
      if (isWrite(st, m.body, writeHelpers)) {
        if (READ_ONLY_POST.test(st) || !rejected(st, m.body)) return;
      } else if (ASSERT.test(st) && REJECT_GETSTATUS.test(st)) {
        // ⑥ 写请求在前面 andReturn()，这里才断言状态码
        const prev = stmts.slice(0, i).reverse().find((x) => isWrite(x, m.body, writeHelpers));
        if (!prev || READ_ONLY_POST.test(prev)) return;
        write = prev;
      } else return;
      let seg = '';
      for (let j = i + 1; j < stmts.length; j++) {
        // 只读的 POST（invite/check）成功不算"下一次成功的写请求"，不截断这一段
        if (isWrite(stmts[j], m.body, writeHelpers) && !READ_ONLY_POST.test(stmts[j]) && isOk(stmts[j], m.body)) break;
        seg += stmts[j] + ';\n';
      }
      const checks = realAssertions(expand(seg, helpers)).map((a) => expand(a, helpers));
      const url = urlOf(write, m.body, writeHelpers);
      const line = st.trim().replace(/\s+/g, ' ').slice(0, 100);
      const where = { test: m.name, line };
      const mailTpl = hitsMailTemplates(write, helpers, consts);
      if (checks.length === 0) out.push({ ...where, why: '被拒之后、下一次成功的写请求之前没有断言核对副作用（字面量断言不算）' });
      else if ((url === null || HIGH_RISK.test(url) || mailTpl) && !checks.some((c) => auditUnchanged(c, stmts.slice(0, i), helpers))) {
        out.push({
          ...where,
          why: (url === null ? 'URL 是变量、看不出是什么接口，按员工、角色、审批接口算：' : '员工、角色、审批的写接口被拒后')
            + '要有断言查 audit_log 并 isEqualTo(被拒之前用同一条 SQL 读出来的值)',
        });
      } else if (mailTpl && !checks.some((c) => MAIL_TEMPLATE_TABLES.some((t) => auditUnchanged(c, stmts.slice(0, i), helpers, t)))) {
        out.push({
          ...where,
          why: '通知模板的写接口被拒后，除了审计还要有断言查 notify_template 或 mail_outbox 的条数并 isEqualTo(被拒之前用同一条 SQL 读出来的值)（多出一个模板版本、一封提醒都是副作用）',
        });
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

/** 同一个目录里所有 Java 文件的方法（给 uncheckedRejections 展开支撑类里的辅助方法） */
function dirHelpers(files) {
  const byDir = new Map();
  for (const f of files) {
    const d = dirname(f);
    if (!byDir.has(d)) byDir.set(d, []);
    byDir.get(d).push(...methods(readFileSync(f, 'utf8')).filter((m) => !m.test).map((m) => [m.name, m.body]));
  }
  return byDir;
}

export function scan(dirs) {
  const problems = [];
  for (const d of dirs) {
    const files = javaTests(d);
    const helpers = dirHelpers(files);
    for (const f of files) for (const p of uncheckedRejections(readFileSync(f, 'utf8'), helpers.get(dirname(f)))) problems.push({ file: f, ...p });
  }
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
