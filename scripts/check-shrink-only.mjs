#!/usr/bin/env node
// "只减不增"的名单和目标分支比，只许删行或改小（crm-shrink-only-check#1；#145 复审 🟡A 记的待办：
// 冻结文件、名单和冻结常量三处一起调高，Java 测试自己看不出来，只有和目标分支比才拦得住）。CI basic 跑：
//   node scripts/check-shrink-only.mjs --base-ref origin/staging
// 所有"只减不增"的名单都登记在下面的 LISTS 一处（包括早就由别的脚本和目标分支比的三张：编号泄露基线、敏感字段扫描登记表、后台入口豁免表，
// 登记成 coveredBy，本脚本只核那个脚本在、CI 在跑它）。每种名单怎么比：
//   set        Java 里 static final Set<String> 字段：head 的每个字符串都要在 base 里（删可以，加、改字都报）；
//   mapKeys    Java 里 static final Map<String, …> 字段（Map.of / Map.ofEntries / Map.entry）：键只许删，值随便改（分类、理由）；
//   int        Java 里 static final int 常量（冻结条数、上限）：只许变小；
//   rows       LeftoverRowsBaseline.ROWS 的写法 e("类", "表", 行数, …)：类、表只许删，行数只许变小；
//   frozenTxt  arch/leftover-rows-frozen.txt（每行"类名 表=行数 …"，# 开头是注释）：同 rows；
//   catalogGap web/admin/src/config/listCatalog.json 里 timeDefault 为 gap 的列表编号：只许删（补上时间筛选改成 30d）。
//   jsKeys     脚本里 `const 名字 = { 键: 值, … };` 的对象字面量（如 check-usdt.mjs 的 ALLOW）：键只许删，值随便改（#265 审查 🟡4）；
//              声明以外出现 名字[…]、名字.x、名字 = …、Object.assign(名字 / defineProperty(名字 直接报（#267 审查 🟡5）。拦不了：先赋给别的变量再改（别名）。
// base 上还没有这个文件 = 第一次引入（只打印，不报）；head 上找不到登记的文件或字段直接报（改名、删名单要同步改这里，审查看得见）。
// 登记全不全：crm-app/src、web/*/src、deploy 下的文件只要写了"只减不增 / 只许删 / 只许减 / 只许变小 / 只许变少 / 只许变短"，
//   就必须在 LISTS 里（或在 MENTIONS_ONLY 写明为什么只是提到、名单在别处）。
// Amos 批准的调高（唯一出口）：PR 正文里一节"## 名单调高（Amos 批准）"，每条一行"- 名单 | 条目 | 旧 → 新 | Amos 原话：「…」 | YYYY-MM-DD"
//   （名单写 listId，如 LeftoverRowsBaseline.java#ROWS）。脚本把这次每一处调高和这一节逐条精确匹配，多一处、少一处、数对不上都报。
//   CI 经环境变量 PR_BODY 传 github.event.pull_request.body（不插进 run 脚本）；push 事件没有正文，任何调高都报。
//   **这一节可以被伪造**（谁都能改 PR 正文）：脚本只保证"调高的和写明的一一对应"，Amos 是否真批了，由主会话核实 Amos 原话后才写这一节、
//   审查对照主会话的记录把关。读的是触发这一轮那一刻的正文：改正文（edited）会触发新一轮；在 Actions 里点"重跑"读的还是旧正文。
//   **残留名单可由主会话批准**（Amos 2026-12-24 授权，原话：「测试验证用的名单，这是不影响功能和逻辑的 内部小问题，不需要问我吧」）：
//   LISTS 里标了 mainSession 的 4 张（LeftoverRowsBaseline 的 ROWS / FROZEN_ENTRIES / FROZEN_TOTAL、leftover-rows-frozen.txt）调高时，
//   第 4 栏可以写"主会话批准（依据 Amos 2026-12-24 授权）：「核实：…」"——主会话先核实"已省尽、原因是只增表"再写，核实内容写在「」里；
//   其他名单（规则 15/18/19 基线、各豁免表等）仍只认"Amos 原话：「…」"，写成主会话批准直接报。整张名单删掉（有 → 无）也仍只认 Amos 原话。
//   哪些名单能由主会话批准，以目标分支那一版 LISTS 的标记为准（同一个 PR 里给别的名单加 mainSession 不算数；目标分支还没有本脚本时看 head）。
//   发版 PR（base 是 main）同样只认它自己正文里的这一节：发版 PR 要把本次发版包含的各 PR 的批准一节合并照抄（#202 审查 C）。
//   目标分支登记过的名单（读 base 上这个脚本的 LISTS）head 上必须原样都在；删掉、改名、挪路径要在这一节写"名单 | 整张名单 | 有 → 无"（#202 审查 A）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：字段改名同时改 LISTS、git mv 同时改 LISTS、删整个文件、base 上字段读不出（不再当第一次引入）、批准写在代码块里；Set 加一条、改一个字；Map 加一个键；冻结常量调大；rows / 冻结文件新类、新表、单条调大（别处调小凑平也报）；
//     名单字段改名或删掉、文件删掉；字段值里藏注释、字符串里带括号和分号、文本块；写了"只减不增"却没登记的新名单。
//   拦不了（靠审查）：先在一个 PR 删掉整个文件合进 staging、下一个 PR 再加回更大的（base 上没有就当第一次引入）；
//     名单不是字面量（拼出来、从别处读）；没写那几个词的新名单；LISTS 本身被改（改这里，审查看得见）；常量引用别的常量（只认整数字面量，认不出直接报）。
import { readFileSync, readdirSync, existsSync, statSync, mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { pathToFileURL } from 'node:url';
import { join, resolve, relative } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(fileURLToPath(import.meta.url), '../..');
const ARCH = 'crm-app/src/test/java/app/crm/arch/';

/** 所有"只减不增"的名单（一处登记） */
export const LISTS = [
  { file: ARCH + 'LeftoverRowsBaseline.java', kind: 'rows', field: 'ROWS', what: '残留行存量名单（类 → 表 → 行数）', mainSession: true },
  { file: ARCH + 'LeftoverRowsBaseline.java', kind: 'int', field: 'FROZEN_ENTRIES', what: '残留行名单冻结条目数', mainSession: true },
  { file: ARCH + 'LeftoverRowsBaseline.java', kind: 'int', field: 'FROZEN_TOTAL', what: '残留行名单冻结总行数', mainSession: true },
  { file: 'crm-app/src/test/resources/arch/leftover-rows-frozen.txt', kind: 'frozenTxt', what: '残留行逐条冻结文件', mainSession: true },
  { file: ARCH + 'PlainReadFirstBaseline.java', kind: 'mapKeys', field: 'ENTRIES', what: '规则 15 存量名单' },
  { file: ARCH + 'PlainReadFirstBaseline.java', kind: 'mapKeys', field: 'FALSE_POSITIVE', what: '规则 15 误报名单' },
  { file: ARCH + 'PlainReadFirstBaseline.java', kind: 'int', field: 'FROZEN', what: '规则 15 存量冻结条数' },
  { file: ARCH + 'PlainReadBaseline.java', kind: 'mapKeys', field: 'ENTRIES', what: '规则 8～10 存量名单' },
  { file: ARCH + 'GapInsertBaseline.java', kind: 'mapKeys', field: 'ENTRIES', what: '规则 18 存量名单' },
  { file: ARCH + 'GapInsertBaseline.java', kind: 'set', field: 'FROZEN_KEYS', what: '规则 18 冻结键' },
  { file: ARCH + 'GapInsertBaseline.java', kind: 'int', field: 'FROZEN', what: '规则 18 存量冻结条数' },
  { file: ARCH + 'AdminErrorKeysTest.java', kind: 'set', field: 'MISSING', what: '后台英文界面缺 err 英文键的存量错误码' },
  { file: ARCH + 'AdminErrorKeysTest.java', kind: 'int', field: 'UNRESOLVED_MAX', what: 'BizException 错误码参数认不出来的调用处上限' },
  { file: ARCH + 'PagingEndpointsTest.java', kind: 'set', field: 'EXEMPT', what: '没分页的老列表豁免' },
  { file: ARCH + 'PagingEndpointsTest.java', kind: 'int', field: 'EXEMPT_MAX', what: '没分页的老列表豁免上限' },
  { file: ARCH + 'ScopeProbeRegistryTest.java', kind: 'mapKeys', field: 'EXEMPT', what: '按单号写接口不写数据范围探测用例的豁免（crm-batch-b#3）' },
  { file: ARCH + 'ParentIbIdSpaceTest.java', kind: 'set', field: 'SKIP', what: '解析不了的 parent_ib_id 片段' },
  { file: ARCH + 'SharedRowsGuardTest.java', kind: 'set', field: 'RESTORES', what: '标了 @RestoresSharedRows 的类' },
  { file: ARCH + 'DataScopeEndpointsTest.java', kind: 'set', field: 'WHITELIST', what: '整个控制器不查数据范围的白名单' },
  { file: ARCH + 'CurrencyUnitTest.java', kind: 'set', field: 'LEGACY_SEEDS', what: '种子还写 USD、上线清单 G1 后台手改的通知模板键' },
  { file: ARCH + 'CurrencyUnitTest.java', kind: 'int', field: 'LAST_LEGACY_VERSION', what: '模板种子允许写 USD 的最后一个迁移版本（调大等于放过新种子）' },
  { file: 'scripts/check-usdt.mjs', kind: 'jsKeys', field: 'ALLOW', what: '前端可以单独写 USD 的文件豁免' },
  { file: 'scripts/check-latest-request.mjs', kind: 'jsKeys', field: 'EXEMPT', what: '列表加载不用 useLatestRequest 的豁免（crm-latest-request#1）' },
  { file: 'scripts/tool-serial-exempt.mjs', kind: 'jsKeys', field: 'TOOL_SERIAL_EXEMPT', what: 'deploy/crm 带安全前缀但不算安全相关的函数（升 TOOL_SERIAL 检查的排除名单，#333 审查 crm-review#54 🔴1）' },
  { file: 'crm-app/src/test/java/app/crm/admin/auth/AuditCategoriesTest.java', kind: 'set', field: 'KNOWN_EXTRA_HIGH', what: '权限点不是 ★、审计却标高危的已知名单' },
  { file: 'web/admin/src/config/listCatalog.json', kind: 'catalogGap', what: '列表时间筛选缺口（timeDefault 为 gap 的列表）' },
  { file: 'crm-app/src/test/java/app/crm/portal/ExternalIdLeakContractTest.java', coveredBy: 'check-leak-baseline.mjs', what: '编号泄露已知问题（PENDING / BASELINE）' },
  { file: 'crm-app/src/test/resources/sensitive-exit-scan.json', coveredBy: 'check-scan-registry.mjs', what: '敏感字段扫描登记表' },
  { file: 'web/admin/src/config/adminEntryExempt.json', coveredBy: 'check-admin-entries.mjs', what: '后台接口入口豁免表' },
  { file: 'scripts/check-lock-index.mjs', coveredBy: 'check-lock-index.mjs', what: '加锁读没钉死索引的例外名单（EXEMPT）' },
];

/** 写了那几个词、但名单在别处（或只是说明）的文件 → 理由 */
export const MENTIONS_ONLY = {
  [ARCH + 'LockOrder.java']: '规则 12 的说明文字，名单是 PlainReadBaseline',
  [ARCH + 'PlainReadFirstTest.java']: '规则 15 的测试，名单是 PlainReadFirstBaseline',
  [ARCH + 'PlainReadTest.java']: '规则 8～12 的测试，名单是 PlainReadBaseline',
  [ARCH + 'LeftoverRowsGuardTest.java']: '残留行检查的测试，名单是 LeftoverRowsBaseline 和冻结文件',
  [ARCH + 'AdminEndpointsListedTest.java']: '说明豁免表 adminEntryExempt.json（check-admin-entries 和目标分支比）',
  'web/admin/src/config/adminEndpoints.json': '全部接口清单（不是只减不增的名单），说明里提到豁免表',
  [ARCH + 'GapInsertTest.java']: '规则 18 的测试，名单是 GapInsertBaseline',
  'scripts/check-shrink-only.mjs': '本检查脚本自己（名单清单 LISTS 就在这里）',
  'scripts/check-shrink-only.test.mjs': '本检查脚本的测试（反例里写的是假名单）',
  'scripts/check-leak-baseline.mjs': '编号泄露基线的比对脚本，名单在 ExternalIdLeakContractTest（已登记 coveredBy）',
  'scripts/check-leak-baseline.test.mjs': '编号泄露基线比对脚本的测试',
  'scripts/check-scan-registry.mjs': '敏感字段扫描登记表的比对脚本，登记表是 sensitive-exit-scan.json（已登记 coveredBy）',
  'scripts/check-admin-entries.mjs': '后台入口豁免表的比对脚本，豁免表是 adminEntryExempt.json（已登记 coveredBy）',
  'scripts/check-admin-entries.test.mjs': '后台入口豁免表比对脚本的测试',
  'scripts/check-lock-index.test.mjs': '加锁读索引检查的测试（反例里写的是假的例外名单）',
  [ARCH + 'LeftoverRowsGuard.java']: '残留行检查本身，名单是 LeftoverRowsBaseline 和冻结文件',
  'crm-app/src/test/java/app/crm/admin/auth/SensitiveExitScanTest.java': '敏感字段扫描本身，登记表是 sensitive-exit-scan.json（check-scan-registry 比）',
  'web/admin/src/listCatalog.test.ts': '列表口径总核的测试，缺口名单是 listCatalog.json 里 timeDefault 为 gap 的列表',
};

export const MARKERS = ['只减不增', '只许删', '只许减', '只许变小', '只许变少', '只许变短', '不许再加', '只能减少', '只许少'];
const SCAN_DIRS = ['crm-app/src', 'web', 'deploy', 'scripts'];
const SCAN_EXT = ['.java', '.json', '.txt', '.ts', '.tsx', '.mjs', '.sh', '.yml', '.yaml', '.sql'];

// ---------------------------------------------------------------- Java 词法（手写，不用正则）

/** 切成记号：{ t: 'str' | 'num' | 'id' | 'op', v }；注释丢掉；字符串（含文本块）、字符字面量按 Java 规则取值 */
export function lex(src) {
  const out = [];
  let i = 0;
  const n = src.length;
  const isId = (c) => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c === '_' || c === '$' || c > '\u007f';
  const isDigit = (c) => c >= '0' && c <= '9';
  while (i < n) {
    const c = src[i];
    if (c === ' ' || c === '\t' || c === '\n' || c === '\r') { i++; continue; }
    if (c === '/' && src[i + 1] === '/') { while (i < n && src[i] !== '\n') i++; continue; }
    if (c === '/' && src[i + 1] === '*') {
      const e = src.indexOf('*/', i + 2);
      if (e < 0) throw new Error('注释没结束');
      i = e + 2;
      continue;
    }
    if (c === '"' && src.startsWith('"""', i)) {
      const e = src.indexOf('"""', i + 3);
      if (e < 0) throw new Error('文本块没结束');
      out.push({ t: 'str', v: src.slice(i + 3, e) });
      i = e + 3;
      continue;
    }
    if (c === '"' || c === "'") {
      let v = '';
      i++;
      while (i < n && src[i] !== c) {
        if (src[i] === '\\') { v += src[i] + src[i + 1]; i += 2; continue; }
        if (src[i] === '\n') throw new Error('字符串没结束');
        v += src[i++];
      }
      if (i >= n) throw new Error('字符串没结束');
      i++;
      out.push({ t: c === '"' ? 'str' : 'chr', v });
      continue;
    }
    if (isDigit(c)) {
      let v = '';
      while (i < n && (isId(src[i]) || src[i] === '.')) v += src[i++];
      out.push({ t: 'num', v });
      continue;
    }
    if (isId(c)) {
      let v = '';
      while (i < n && isId(src[i])) v += src[i++];
      out.push({ t: 'id', v });
      continue;
    }
    out.push({ t: 'op', v: c });
    i++;
  }
  return out;
}

/** 字段 name 的初始化表达式的记号（static final … name = … ;），找不到返回 null；同名字段出现两次报错 */
export function fieldInit(toks, name) {
  let found = null;
  for (let i = 1; i + 1 < toks.length; i++) {
    if (toks[i].t !== 'id' || toks[i].v !== name || toks[i + 1].v !== '=' || toks[i + 1].t !== 'op' || toks[i + 2]?.v === '=') continue;
    // 往前到上一个 ; { } 为止，要有 static 和 final（是字段声明，不是赋值、局部变量）
    let j = i - 1;
    let st = false;
    let fi = false;
    while (j >= 0 && !(toks[j].t === 'op' && (toks[j].v === ';' || toks[j].v === '{' || toks[j].v === '}'))) {
      if (toks[j].t === 'id' && toks[j].v === 'static') st = true;
      if (toks[j].t === 'id' && toks[j].v === 'final') fi = true;
      j--;
    }
    if (!st || !fi) continue;
    if (found) throw new Error(`字段 ${name} 声明了两次`);
    let depth = 0;
    let k = i + 2;
    const body = [];
    for (; k < toks.length; k++) {
      const x = toks[k];
      if (x.t === 'op' && (x.v === '(' || x.v === '{' || x.v === '[')) depth++;
      if (x.t === 'op' && (x.v === ')' || x.v === '}' || x.v === ']')) depth--;
      if (x.t === 'op' && x.v === ';' && depth === 0) break;
      body.push(x);
    }
    if (k >= toks.length) throw new Error(`字段 ${name} 没有以 ; 结束`);
    found = body;
  }
  return found;
}

/** 脚本里 const name = { … }; 的初始化记号（export const 也认），找不到返回 null；声明两次报错 */
export function jsConstInit(toks, name) {
  let found = null;
  for (let i = 1; i + 1 < toks.length; i++) {
    if (toks[i].t !== 'id' || toks[i].v !== name || toks[i - 1].t !== 'id' || toks[i - 1].v !== 'const' || toks[i + 1].v !== '=') continue;
    if (found) throw new Error(`常量 ${name} 声明了两次`);
    let depth = 0;
    let k = i + 2;
    const body = [];
    for (; k < toks.length; k++) {
      const x = toks[k];
      if (x.t === 'op' && (x.v === '(' || x.v === '{' || x.v === '[')) depth++;
      if (x.t === 'op' && (x.v === ')' || x.v === '}' || x.v === ']')) depth--;
      if (x.t === 'op' && x.v === ';' && depth === 0) break;
      body.push(x);
    }
    if (k >= toks.length) throw new Error(`常量 ${name} 没有以 ; 结束`);
    found = body;
  }
  return found;
}

/**
 * 声明以外往对象里加键的写法（#267 审查 🟡5）：name[…]、name.x = / name.x、name = …、Object.assign(name / defineProperty(name / defineProperties(name。
 * 返回找到的写法说明；空表示没有。拦不了（靠审查）：先把对象赋给别的变量再改（别名）、eval 这类
 */
export function jsLateWrites(toks, name) {
  const out = [];
  for (let i = 0; i < toks.length; i++) {
    const x = toks[i];
    if (x.t !== 'id' || x.v !== name) continue;
    if (toks[i - 1]?.t === 'id' && toks[i - 1].v === 'const') continue;
    const next = toks[i + 1];
    if (next?.t === 'op' && (next.v === '[' || next.v === '.')) out.push(`${name}${next.v}…`);
    else if (next?.t === 'op' && next.v === '=' && toks[i + 2]?.v !== '=') out.push(`${name} = …`);
    const fn = toks[i - 2];
    if (toks[i - 1]?.t === 'op' && toks[i - 1].v === '(' && fn?.t === 'id' && ['assign', 'defineProperty', 'defineProperties'].includes(fn.v)) out.push(`${fn.v}(${name}`);
  }
  return out;
}

/** { 'a': '理由', b: '理由' } → ['a', 'b']；只认对象字面量，键要是字符串或标识符（展开、计算键认不出直接报） */
export function parseJsKeys(body) {
  if (body[0]?.t !== 'op' || body[0].v !== '{' || body[body.length - 1]?.v !== '}') throw new Error('要是对象字面量 { … }');
  const keys = [];
  let depth = 0;
  let expectKey = true;
  for (let k = 0; k < body.length; k++) {
    const x = body[k];
    if (x.t === 'op' && (x.v === '(' || x.v === '{' || x.v === '[')) {
      if (depth === 1 && expectKey) throw new Error('对象的键要是字符串或标识符（不认展开 … 和计算键）');
      depth++;
      continue;
    }
    if (x.t === 'op' && (x.v === ')' || x.v === '}' || x.v === ']')) { depth--; continue; }
    if (depth !== 1) continue;
    if (x.t === 'op' && x.v === ',') { expectKey = true; continue; }
    if (!expectKey) continue;
    if ((x.t === 'str' || x.t === 'chr' || x.t === 'id') && body[k + 1]?.t === 'op' && body[k + 1].v === ':') {
      keys.push(x.v);
      expectKey = false;
      continue;
    }
    throw new Error('对象的键要是字符串或标识符（不认展开 … 和计算键）');
  }
  return keys;
}

/** 把 "a" + "b" 这样的字面量相加合成一个字符串记号 */
function joinPlus(body) {
  const out = [];
  for (let i = 0; i < body.length; i++) {
    const x = body[i];
    if (x.t === 'str' && out.length >= 2 && out[out.length - 1].t === 'op' && out[out.length - 1].v === '+' && out[out.length - 2].t === 'str') {
      out.pop();
      out[out.length - 1] = { t: 'str', v: out[out.length - 1].v + x.v };
      continue;
    }
    out.push(x);
  }
  return out;
}

/** 按顶层逗号切开括号里的参数（body 从 '(' 开始） */
function args(body, start) {
  const out = [];
  let cur = [];
  let depth = 0;
  for (let k = start; k < body.length; k++) {
    const x = body[k];
    if (x.t === 'op' && (x.v === '(' || x.v === '{' || x.v === '[')) { depth++; if (depth === 1) continue; }
    if (x.t === 'op' && (x.v === ')' || x.v === '}' || x.v === ']')) { depth--; if (depth === 0) { if (cur.length) out.push(cur); return { list: out, end: k }; } }
    if (depth === 1 && x.t === 'op' && x.v === ',') { out.push(cur); cur = []; continue; }
    cur.push(x);
  }
  throw new Error('括号没配上');
}

/** Set.of("a", "b") → ['a', 'b']；元素都要是字符串字面量（可以 + 拼接） */
export function parseSet(body) {
  const b = joinPlus(body);
  const at = b.findIndex((x) => x.t === 'op' && x.v === '(');
  if (at < 0) throw new Error('不是 Set.of(…) 写法');
  return args(b, at).list.map((a) => {
    if (a.length !== 1 || a[0].t !== 'str') throw new Error('Set 的元素要是字符串字面量');
    return a[0].v;
  });
}

/** Map.of("k", v, …) / Map.ofEntries(Map.entry("k", v), …) → 键数组 */
export function parseMapKeys(body) {
  const b = joinPlus(body);
  const ofAt = b.findIndex((x, k) => x.t === 'id' && (x.v === 'of' || x.v === 'ofEntries') && b[k + 1]?.v === '(');
  if (ofAt < 0) throw new Error('不是 Map.of / Map.ofEntries 写法');
  const list = args(b, ofAt + 1).list;
  if (b[ofAt].v === 'of') {
    if (list.length % 2) throw new Error('Map.of 参数个数不是偶数');
    return list.filter((_, k) => k % 2 === 0).map((a) => {
      if (a.length !== 1 || a[0].t !== 'str') throw new Error('Map 的键要是字符串字面量');
      return a[0].v;
    });
  }
  return list.map((a) => {
    const e = a.findIndex((x, k) => x.t === 'id' && x.v === 'entry' && a[k + 1]?.v === '(');
    if (e < 0) throw new Error('Map.ofEntries 的元素要是 Map.entry(…)');
    const kv = args(a, e + 1).list;
    if (kv.length !== 2 || kv[0].length !== 1 || kv[0][0].t !== 'str') throw new Error('Map.entry 的键要是字符串字面量');
    return kv[0][0].v;
  });
}

/** static final int X = 123; → 123（只认整数字面量） */
export function parseInt1(body) {
  if (body.length !== 1 || body[0].t !== 'num' || [...body[0].v].some((c) => c < '0' || c > '9')) throw new Error('冻结常量要是整数字面量');
  return Number(body[0].v);
}

/** Map.ofEntries(e("类", "表", 3, ACTIVE, 2), …) → { 类: { 表: 行数 } }；键可以是字符串或常量名（ACTIVE 记成常量名） */
export function parseRows(body) {
  const b = joinPlus(body);
  const at = b.findIndex((x, k) => x.t === 'id' && x.v === 'ofEntries' && b[k + 1]?.v === '(');
  if (at < 0) throw new Error('不是 Map.ofEntries(e(…), …) 写法');
  const out = {};
  for (const a of args(b, at + 1).list) {
    if (a[0]?.t !== 'id' || a[0].v !== 'e' || a[1]?.v !== '(') throw new Error('ROWS 的元素要是 e(…)');
    const kv = args(a, 1).list;
    if (kv.length < 3 || kv.length % 2 !== 1 || kv.some((x) => x.length !== 1)) throw new Error('e(类, 键, 数, …) 参数不对');
    const cls = kv[0][0];
    if (cls.t !== 'str') throw new Error('e(…) 的类名要是字符串字面量');
    if (out[cls.v]) throw new Error(`ROWS 里 ${cls.v} 出现两次`);
    const m = {};
    for (let k = 1; k < kv.length; k += 2) {
      const key = kv[k][0];
      const num = kv[k + 1][0];
      if ((key.t !== 'str' && key.t !== 'id') || num.t !== 'num') throw new Error(`${cls.v} 的键、行数写法不对`);
      m[key.v] = parseInt1([num]);
    }
    out[cls.v] = m;
  }
  return out;
}

/** 冻结文件：每行"类名 表=行数 …"，# 开头和空行跳过 */
export function parseFrozenTxt(text) {
  const out = {};
  for (const raw of text.split('\n')) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const parts = line.split(' ').filter(Boolean);
    if (out[parts[0]]) throw new Error(`冻结文件里 ${parts[0]} 出现两次`);
    const m = {};
    for (const p of parts.slice(1)) {
      const eq = p.indexOf('=');
      if (eq <= 0) throw new Error(`冻结文件这一项写法不对：${p}`);
      m[p.slice(0, eq)] = parseInt1([{ t: 'num', v: p.slice(eq + 1) }]);
    }
    out[parts[0]] = m;
  }
  return out;
}

/** listCatalog.json → timeDefault 为 gap 的列表编号 */
export function parseCatalogGap(text) {
  const c = JSON.parse(text);
  if (!Array.isArray(c?.lists)) throw new Error('listCatalog.json 要有 lists 数组');
  return c.lists.filter((l) => l?.timeDefault === 'gap').map((l) => String(l.id));
}

// ---------------------------------------------------------------- 比较

/** 读出一个名单的值（head 或 base 的文件内容） */
export function read(list, text) {
  if (list.kind === 'frozenTxt') return parseFrozenTxt(text);
  if (list.kind === 'catalogGap') return parseCatalogGap(text);
  if (list.kind === 'jsKeys') {
    const toks = lex(text);
    const late = jsLateWrites(toks, list.field);
    if (late.length) throw new Error(`${list.field} 只许在声明里写，声明以外不许加键：${late.join('；')}`);
    const js = jsConstInit(toks, list.field);
    if (!js) throw new Error(`找不到常量 ${list.field}`);
    return parseJsKeys(js);
  }
  const body = fieldInit(lex(text), list.field);
  if (!body) throw new Error(`找不到字段 ${list.field}`);
  if (list.kind === 'set') return parseSet(body);
  if (list.kind === 'mapKeys') return parseMapKeys(body);
  if (list.kind === 'int') return parseInt1(body);
  if (list.kind === 'rows') return parseRows(body);
  throw new Error(`不认识的名单类型 ${list.kind}`);
}

/**
 * head 比 base 多出来、变大的每一处：{ entry, from, to, msg }。entry 是条目（rows 写"类 表"，int 写"-"，set / map 写那一条本身），
 * from / to 是旧值、新值（新加的条目 from 写"无"，set / map 的 to 写"有"）。空表示只删、只改小。
 */
export function grownItems(kind, head, base) {
  const out = [];
  if (kind === 'set' || kind === 'mapKeys' || kind === 'catalogGap' || kind === 'jsKeys') {
    const b = new Set(base);
    for (const k of head) if (!b.has(k)) out.push({ entry: k, from: '无', to: '有', msg: `多了一条：${k}` });
  } else if (kind === 'int') {
    if (head > base) out.push({ entry: '-', from: String(base), to: String(head), msg: `${base} → ${head}，调大了` });
  } else if (kind === 'rows' || kind === 'frozenTxt') {
    for (const [cls, m] of Object.entries(head)) {
      const was = base[cls];
      for (const [k, v] of Object.entries(m)) {
        if (!was) out.push({ entry: `${cls} ${k}`, from: '无', to: String(v), msg: `多了一个类：${cls}（${k}=${v}）` });
        else if (!(k in was)) out.push({ entry: `${cls} ${k}`, from: '无', to: String(v), msg: `${cls} 多了一项 ${k}=${v}` });
        else if (v > was[k]) out.push({ entry: `${cls} ${k}`, from: String(was[k]), to: String(v), msg: `${cls} ${k}：${was[k]} → ${v}，调大了` });
      }
    }
  } else out.push({ entry: '?', from: '?', to: '?', msg: `不认识的名单类型 ${kind}` });
  return out;
}

/** 只要说明文字（测试和报错用） */
export function grown(kind, head, base) {
  return grownItems(kind, head, base).map((g) => g.msg);
}

/** 名单在批准一节里的名字：文件名（不带目录）#字段，冻结文件只写文件名 */
export function listId(l) {
  return l.file.split('/').pop() + (l.field ? '#' + l.field : '');
}

export const APPROVAL_HEADING = '## 名单调高（Amos 批准）';
/** 残留名单（LISTS 里 mainSession: true）第 4 栏可用的写法前缀；依据 Amos 2026-12-24 原话「测试验证用的名单，这是不影响功能和逻辑的 内部小问题，不需要问我吧」 */
export const MAIN_SESSION_PREFIX = '主会话批准（依据 Amos 2026-12-24 授权）：「';
const AMOS_PREFIX = 'Amos 原话：「';

/**
 * 读 PR 正文里"## 名单调高（Amos 批准）"一节（到下一个 ## 标题为止），每条一行：
 *   - 名单 | 条目 | 旧 → 新 | Amos 原话：「…」 | YYYY-MM-DD
 *   残留名单还可以写 - 名单 | 条目 | 旧 → 新 | 主会话批准（依据 Amos 2026-12-24 授权）：「核实：…」 | YYYY-MM-DD（by = 'main'，能不能用由 matchApprovals 按名单判）
 * 名单写 listId（如 LeftoverRowsBaseline.java#ROWS、leftover-rows-frozen.txt），条目同 grownItems 的 entry。
 * 返回 { items: [{ id, entry, from, to, by: 'amos' | 'main' }], bad: [格式问题] }。这一节没有返回空。
 * **这一节谁都能写（PR 正文可以被伪造）**：脚本只核"调高的每一处都在这里逐条写明、这里写的每一条都真的调高了"，
 *   Amos 是不是真批了，由主会话核实原话后才写这一节、审查对照主会话记录把关。
 */
export function parseApprovals(body) {
  const items = [];
  const bad = [];
  if (!body) return { items, bad };
  // 代码块（``` 围起来的）里的内容不算：说明文字里举例写的标题和条目不当真（#202 审查 D1）
  const lines = [];
  let fence = false;
  for (const raw of String(body).split('\n')) {
    const x = raw.replace('\r', '');
    if (x.trim().startsWith('```')) { fence = !fence; lines.push(''); continue; }
    lines.push(fence ? '' : x);
  }
  const at = lines.findIndex((x) => x.trim() === APPROVAL_HEADING);
  if (at < 0) return { items, bad };
  if (lines.findIndex((x, k) => k > at && x.trim() === APPROVAL_HEADING) >= 0) bad.push(`PR 正文里"${APPROVAL_HEADING}"出现了两次`);
  for (let k = at + 1; k < lines.length; k++) {
    const line = lines[k].trim();
    if (line.startsWith('## ') || line === '##') break;
    if (!line.startsWith('- ')) continue;
    const parts = line.slice(2).split(' | ').map((x) => x.trim());
    const arrow = parts[2] ? parts[2].split(' → ') : [];
    const quote = parts[3] ?? '';
    const date = parts[4] ?? '';
    const dateOk = date.length === 10 && date[4] === '-' && date[7] === '-' && [...date].every((c, i) => i === 4 || i === 7 || (c >= '0' && c <= '9'));
    const prefix = [AMOS_PREFIX, MAIN_SESSION_PREFIX].find((x) => quote.startsWith(x));
    if (parts.length !== 5 || arrow.length !== 2 || !prefix || !quote.endsWith('」') || [...quote].length <= [...prefix].length + 1 || !dateOk) {
      bad.push(`批准一节这一行格式不对（要写成"- 名单 | 条目 | 旧 → 新 | Amos 原话：「…」 | YYYY-MM-DD"；残留名单也可写"${MAIN_SESSION_PREFIX}核实：…」"）：${line}`);
      continue;
    }
    items.push({ id: parts[0], entry: parts[1], from: arrow[0].trim(), to: arrow[1].trim(), by: prefix === AMOS_PREFIX ? 'amos' : 'main' });
  }
  return { items, bad };
}

/** 调高的地方和批准一节逐条精确匹配：没写批准的调高报，批准了却没调高（或数对不上）的也报 */
export const RELEASE_HINT = '发版 PR 要把本次发版包含的各 PR 的批准一节合并照抄';

/** mainIds：可由主会话批准的名单 listId（默认取 LISTS 里 mainSession 的；checkRepo 按目标分支那一版传） */
export function matchApprovals(found, approvals, baseRef = '', mainIds = new Set(LISTS.filter((l) => l.mainSession).map(listId))) {
  // 发版 PR（base 是 main）：批准只认发版 PR 正文里照抄过来的这一节，格式和匹配规则不变（#202 审查 C，主会话定）
  const release = String(baseRef).endsWith('main') ? `；${RELEASE_HINT}` : '';
  const key = (x) => [x.id, x.entry, x.from, x.to].join(' | ');
  const want = new Map(found.map((g) => [key(g), g]));
  const got = new Map();
  const bad = [];
  for (const a of approvals) {
    if (got.has(key(a))) bad.push(`批准一节写了两次：${key(a)}`);
    if (a.by === 'main' && (!mainIds.has(a.id) || a.entry === '整张名单')) {
      bad.push(`${key(a)}：这张名单${a.entry === '整张名单' ? '整张删掉' : '调高'}只认 Amos 原话（主会话批准只用于残留名单的调高：${[...mainIds].join('、') || '目标分支上没有'}）`);
      continue;
    }
    got.set(key(a), a);
  }
  for (const [k, g] of want) if (!got.has(k)) bad.push(`${g.where}：${g.msg}（只许删、只许改小；Amos 批准的要在 PR 正文"${APPROVAL_HEADING}"一节逐条写：- ${g.id} | ${g.entry} | ${g.from} → ${g.to} | Amos 原话：「…」 | YYYY-MM-DD${mainIds.has(g.id) && g.entry !== '整张名单' ? `；这张是残留名单，主会话核实"已省尽、原因是只增表"后也可写"${MAIN_SESSION_PREFIX}核实：…」"` : ''}${release}）`);
  for (const k of got.keys()) if (!want.has(k)) bad.push(`PR 正文"${APPROVAL_HEADING}"写了这一条，但这次没有对应的调高（多写、写错数都算）：${k}`);
  return bad;
}

function walk(dir, root, out) {
  if (!existsSync(join(root, dir))) return;
  for (const name of readdirSync(join(root, dir))) {
    if (name === 'node_modules' || name === 'dist' || name === 'target' || name.startsWith('.')) continue;
    const p = join(dir, name);
    if (statSync(join(root, p)).isDirectory()) walk(p, root, out);
    else if (SCAN_EXT.some((e) => name.endsWith(e))) out.push(p);
  }
}

/** 写了"只减不增"那几个词、却既不在 LISTS 也不在 MENTIONS_ONLY 的文件 */
export function unregistered(root = ROOT, lists = LISTS) {
  const files = [];
  for (const d of SCAN_DIRS) walk(d, root, files);
  const known = new Set([...lists.map((l) => l.file), ...Object.keys(MENTIONS_ONLY)]);
  return files
    .map((f) => relative(root, join(root, f)).split('\\').join('/'))
    .filter((f) => !known.has(f) && MARKERS.some((m) => readFileSync(join(root, f), 'utf8').includes(m)))
    .map((f) => `${f} 写了"只减不增"一类的话，但没登记进 scripts/check-shrink-only.mjs 的 LISTS（名单）或 MENTIONS_ONLY（只是提到）`);
}

/** 登记表自己：文件都在（MENTIONS_ONLY 的也在）、coveredBy 的脚本在且 CI 在跑、理由够长 */
export function registryProblems(root = ROOT, lists = LISTS) {
  const bad = [];
  const ci = existsSync(join(root, '.github/workflows/ci.yml')) ? readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8') : '';
  for (const l of lists) {
    if (!existsSync(join(root, l.file))) bad.push(`登记的名单文件不在了：${l.file}（改名、删名单要同步改 LISTS）`);
    if (l.coveredBy) {
      if (!existsSync(join(root, 'scripts', l.coveredBy))) bad.push(`${l.file} 登记由 ${l.coveredBy} 比，但脚本不在`);
      if (!ci.includes(`node scripts/${l.coveredBy} --base-ref`)) bad.push(`${l.file} 登记由 ${l.coveredBy} 和目标分支比，但 ci.yml 里没有这样跑它`);
    } else if (!['set', 'mapKeys', 'int', 'rows', 'frozenTxt', 'catalogGap', 'jsKeys'].includes(l.kind)) bad.push(`${l.file} 名单类型 ${l.kind} 不认识`);
  }
  for (const [f, why] of Object.entries(MENTIONS_ONLY)) {
    if (root === ROOT && !existsSync(join(root, f))) bad.push(`MENTIONS_ONLY 的文件不在了：${f}`);
    if ([...why].length < 10) bad.push(`MENTIONS_ONLY ${f} 理由不到 10 个字`);
  }
  return bad;
}

/** 名单的身份：路径、类型、字段、由哪个脚本比（四样都一样才算同一张） */
export function listKey(l) {
  return [l.file, l.kind ?? '', l.field ?? '', l.coveredBy ?? ''].join(' | ');
}

/**
 * 目标分支那一版的 LISTS（#202 审查 A）：取 base 上的 scripts/check-shrink-only.mjs，放到临时目录里用子进程 import 出 LISTS。
 * base 是目标分支（受保护，不是这个 PR 改的），执行它是安全的。base 上还没有这个脚本返回 null（第一次引入）；有脚本但取不出 LISTS 抛错。
 */
export function baseLists(baseRef, root = ROOT) {
  let text;
  try {
    text = execFileSync('git', ['show', `${baseRef}:scripts/check-shrink-only.mjs`], { cwd: root, stdio: 'pipe' }).toString();
  } catch {
    return null;
  }
  const dir = mkdtempSync(join(tmpdir(), 'shrink-base-'));
  try {
    const f = join(dir, 'base.mjs');
    writeFileSync(f, text);
    const code = `import(${JSON.stringify(pathToFileURL(f).href)}).then((m) => process.stdout.write(JSON.stringify(m.LISTS)))`;
    const out = execFileSync(process.execPath, ['--input-type=module', '-e', code], { stdio: 'pipe' }).toString();
    const lists = JSON.parse(out);
    if (!Array.isArray(lists)) throw new Error('LISTS 不是数组');
    return lists;
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/** 目标分支登记过、head 上不在了（删掉、改名、挪路径、改类型）的名单：每张算一处"整张名单 有 → 无"，要批准 */
export function removedLists(base, head) {
  if (!base) return [];
  const have = new Set(head.map(listKey));
  return base.filter((b) => !have.has(listKey(b))).map((b) => ({
    id: listId(b), entry: '整张名单', from: '有', to: '无', where: `目标分支登记的 ${listKey(b)}`,
    msg: '这张名单在 head 的 LISTS 里不在了（删掉、改名、挪路径、改类型都算）',
  }));
}

export function checkRepo(baseRef, root = ROOT, prBody = '', headLists = LISTS) {
  if (!baseRef) return ['要给 --base-ref（和哪个分支上的名单比"只许删、只许改小"）'];
  try {
    execFileSync('git', ['rev-parse', '--verify', `${baseRef}^{commit}`], { cwd: root, stdio: 'pipe' });
  } catch {
    return [`取不到 ${baseRef}（先 git fetch）`];
  }
  const bad = [...registryProblems(root, headLists), ...unregistered(root, headLists)];
  const found = [];
  let base0 = null;
  try {
    base0 = baseLists(baseRef, root);
  } catch (e) {
    bad.push(`读不出 ${baseRef} 上 scripts/check-shrink-only.mjs 的 LISTS：${e.message}`);
  }
  if (base0 === null) console.log(`${baseRef} 上还没有 scripts/check-shrink-only.mjs，名单登记当第一次引入`);
  found.push(...removedLists(base0, headLists));
  for (const l of headLists) {
    if (l.coveredBy || !existsSync(join(root, l.file))) continue;
    const name = `${l.file}${l.field ? '#' + l.field : ''}（${l.what}）`;
    let head;
    try {
      head = read(l, readFileSync(join(root, l.file), 'utf8'));
    } catch (e) {
      bad.push(`${name} 读不出来：${e.message}`);
      continue;
    }
    let baseText = null;
    try {
      baseText = execFileSync('git', ['show', `${baseRef}:${l.file}`], { cwd: root, stdio: 'pipe' }).toString();
    } catch {
      if (base0 && base0.some((b) => listKey(b) === listKey(l))) bad.push(`${name}：${baseRef} 登记过这张名单，却取不到它的文件`);
      else console.log(`${baseRef} 上还没有 ${l.file}，当第一次引入`);
      continue;
    }
    let base;
    try {
      base = read(l, baseText);
    } catch (e) {
      // 目标分支有这个文件却读不出字段：不再当第一次引入（#202 审查 A：先改名字段再加回更大的）
      bad.push(`${name}：${baseRef} 上有这个文件，但读不出这张名单（${e.message}）；名单改名、挪位置要同步改 LISTS 并在批准一节写明`);
      continue;
    }
    for (const g of grownItems(l.kind, head, base)) found.push({ ...g, id: listId(l), where: `${name} 和 ${baseRef} 比` });
  }
  const { items, bad: fmt } = parseApprovals(prBody);
  for (const a of items) if (![...headLists, ...(base0 ?? [])].some((l) => listId(l) === a.id)) fmt.push(`批准一节的名单 ${a.id} 不在 LISTS 里（head 和目标分支都没有）`);
  // 能由主会话批准的名单：head 标了 mainSession，且目标分支那一版也标了（目标分支还没有本脚本时只看 head）
  const mainIds = new Set(headLists.filter((l) => l.mainSession && (!base0 || base0.some((b) => listKey(b) === listKey(l) && b.mainSession))).map(listId));
  const ok = found.filter((g) => items.some((a) => a.id === g.id && a.entry === g.entry && a.from === g.from && a.to === g.to && (a.by !== 'main' || (mainIds.has(a.id) && a.entry !== '整张名单'))));
  if (ok.length) console.log(`按 PR 正文"${APPROVAL_HEADING}"放行 ${ok.length} 处调高：\n  ${ok.map((g) => `${g.id} | ${g.entry} | ${g.from} → ${g.to}`).join('\n  ')}`);
  return [...bad, ...fmt, ...matchApprovals(found, items, baseRef, mainIds)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const i = process.argv.indexOf('--base-ref');
  // PR 正文从环境变量 PR_BODY 读（CI 里经 env 传 github.event.pull_request.body，不插进 run 脚本，防注入）；push 事件为空
  const found = checkRepo(i > 0 ? process.argv[i + 1] : null, ROOT, process.env.PR_BODY ?? '');
  if (found.length) {
    console.error(`"只减不增"的名单变多了，${found.length} 处：\n  ${found.join('\n  ')}`);
    process.exit(1);
  }
  console.log(`"只减不增"的名单除 PR 正文批准的以外都没变多（${LISTS.length} 张，其中 ${LISTS.filter((l) => l.coveredBy).length} 张由别的脚本比）`);
}
