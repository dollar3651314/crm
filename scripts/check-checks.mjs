#!/usr/bin/env node
// 机器检查的机器检查（C165 ③：《机器检查自己能被绕过》已出现 3 次——PR #12 运维安全审查 🟢1、PR #13 测试审查 🟡1🟡2、PR #14 测试审查 🟢4，
// 都是检查脚本被新写法骗过、事后才补反例；第 3 次起改成机器检查）。
// PR #15 测试审查 🟡1🟡2 用 14 种写法骗过了第一版（跳过、吞失败、筛用例、用例边界），这一版改成**白名单**：只认一种写法，别的一律报。
//
// 约定（写进了项目地图"不能破坏的约定"第 25 条）：
//   每个 scripts/check-*.mjs 都要有同名的 scripts/check-*.test.mjs，里面至少一条有效的"绕过组"用例，所有标了"绕过："的用例都必须有效：
//   ① 顶格写成 test('绕过：…', () => { … }) 或 it(…)：test / it 后面不许有 .skip / .only 之类；只许两个参数（不许传选项）；
//      用例名是字面量、以"绕过："（全角冒号）开头；用例函数只许是不带参数的箭头函数（() => / async () =>），拿不到测试上下文 t；
//   ② 用例体（按括号配对取到 test( 对应的 ) 为止）里不许出现 skip、todo 这两个词（字符串里也算），不许再开子测试；
//   ③ 用例体里调到被测脚本：直接用从 ./check-*.mjs 引进来的名字，或者调同文件顶格定义、本身用到这些名字的辅助函数，或者写了脚本文件名（子进程跑脚本）；
//   ④ 用例体里有真的断言：node:assert 引进来的名字（assert(…)、assert.xxx(…)、解构出来的 deepEqual(…)），参数里有变量或调用；
//      或者调了顶格定义、本身有这种断言的辅助函数；用到的辅助函数里也不许出现 skip、todo；
//   ⑤ 整个文件：不许 .only / only:、describe.skip；test、it 只许从 node:test 引进来，不许重新绑定（const test = …、test = …、import { x as test }）；
//      不许改 node:assert 的成员（assert.ok = …）；不许碰 process.exit / exitCode / on / once / kill / abort。
//   用例体里写的是"该被拦下的绕过写法"，断言脚本拦下了它们。字面上就得带 skip / todo 的反例（测"跳过的用例不算"这类）照常写，只是不标"绕过："。
// CI（白名单）：ci.yml 里跑 scripts/*.test.mjs 的那一步只许有 name 和 run 两个键、run 只许是 scripts/node-junit.sh reports scripts/*.test.mjs 这一行；
//   跑 node scripts/check-checks.mjs 的那一步也一样（PR #15 运维安全审查 🟢2）；这两步所在的 job 只许有 JOB_KEYS 里的键（没有 if / continue-on-error / defaults / container 等），
//   job 里不许写 GITHUB_ENV / GITHUB_PATH；ci-ok 的 needs 里要有这个 job；整个 ci.yml 不许有 defaults、合并键 <<、带 shell 的步骤，不许出现 NODE_OPTIONS；
//   ci.yml 用 YAML 解析器（yaml 2.9.1，scripts/package.json 锁版本）读，带引号的键、流式写法、锚点都按真正的键算（PR #16 测试审查 🟡1）；scripts/node-junit.sh 去掉注释和空行后要和下面 RUNNER 一字不差（改它要同时改这里，审查看得见）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：a 没有测试文件 / 测试文件改名放别处；b 标记写在注释、字符串（含多行模板字符串里的一行）、缩进的用例、模板字符串拼的名字里；
//     c 跳过：test.skip / todo / only、选项（字面量、变量、展开、计算属性都不许传选项）、t.skip() / t['skip']()（用例函数不许带参数）、
//       子测试、const test = t0.skip 换掉 test、文件里别的用例 .only、describe.skip；
//     d 用例体没调被测脚本、测的是拷贝、被测脚本的名字只在字符串里；e 没有断言、断言只有字面量；
//     f CI：那一步（跑测试的、跑 check-checks 自己的两步都管）加 if、continue-on-error、env（含 NODE_OPTIONS）、|| true、|| echo、; exit 0、set +e，job 级 if / continue-on-error / defaults、
//       带引号的键（"if"、'continue-on-error'、"shell"）、顶层 defaults、合并键 <<、流式写法和锚点、前面的步骤写 GITHUB_ENV，ci-ok 不等这个 job；node-junit.sh 改成 exit 0、set +e、加 --test-skip-pattern / --test-name-pattern / --test-only、
//       || fail=1 只写在注释里；g 用例边界：test 后面顶格再定义一个不调用的函数，里面的断言不算进用例。
//   拦不了（只能靠审查）：h 断言恒真但带着被测函数（assert.ok(check(x) !== undefined)）；i 绕过组里放的不是真绕过写法；
//     j 控制流里藏掉断言（if (false)、提前 return、try / catch 吞掉断言失败、没 await 的 promise）；
//     k 被测脚本自己认出"在测试里"就放行（例如看 NODE_TEST_CONTEXT）；l 用 node:test 的 mock 替换 assert 或被测函数、Object.defineProperty 改模块；
//     m 动态拼出的成员名（assert['dee' + 'pEqual'] = …）；n 不叫 scripts/check-*.mjs 的检查（deploy/crm.test.mjs、LockingReadTest、ci-coverage.sh）；
//     o CI 里别的 job 改坏工作区（只看这一步所在的 job）、同一个 job 里前面的步骤改坏文件、工作流级 env 以外的手段（.npmrc、node --env-file 之类）；
//     p GitHub 和 yaml 库对 YAML 的理解不一样的地方（例如 GitHub 认不认合并键没核实，这里一律拒）。
//   误报（宁可多报，下面这些写法要换个写法）：辅助函数套两层以上才调到被测脚本或断言；不用 node:assert 的断言（expect 之类）；
//     要传选项、要用测试上下文 t 的用例；字面上带 skip / todo 的反例（不标"绕过："就行）；测试文件里正当使用 process.on 之类。
// 用法：node scripts/check-checks.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import ts from 'typescript';

/**
 * 先选解析器（PR #21 审查 🟡1：check-e2e-text 第一版手写词法 + 正则被注释、嵌套对象、{}/2 骗过；《机器检查自己能被绕过》第 14 次；
 * 第 2 轮复审 🟢1 补全"什么算用了正则"和扫描范围，第 15 次）：
 * scripts/ 下所有 .mjs（含子目录，不含 .test.mjs 和 node_modules）只要用了正则，就必须在这里登记理由——为什么读的东西没法或不值得用解析器。
 * "用了正则"（用 TypeScript 编译器 API 解析脚本本身来认，注释和字符串里的不算）：正则字面量；出现 RegExp 这个标识符
 *   （RegExp(…)、new RegExp(…)、const R = RegExp、globalThis.RegExp、Reflect.construct(RegExp, …) 都算）；调用 .match / .matchAll / .search
 *   （传字符串也会被隐式转成正则）。名单每一行都要仍然有效：脚本存在、还在用正则、理由至少 10 个字。
 * 被扫的脚本 import 的本地模块：scripts/ 里的本来就在扫描范围里；import / export from 到 scripts/ 外面（'../…'）的直接报，扫不到的不许引。
 * 脚本解析出错（parseDiagnostics 非空）直接报"解析不了"。
 * 新脚本读源码优先用解析器（JS/TS 用 typescript、YAML 用 yaml，都钉在 scripts/package.json），不进这个名单。
 * 拦不了：不用正则、靠 indexOf / 逐字符循环手写扫描的脚本（看不出来，靠审查）；动态 import(…)、require(…) 拼路径引别处的模块；
 *   动态拼出来的名字（globalThis['Reg' + 'Exp']、str['mat' + 'ch']）；登记的理由写得不实（靠审查）。
 */
export const HAND_SCAN = {
  'check-revert-proof.mjs': '读的是 git diff 的文本（按行）和 PR 正文 Markdown（按行找一节）；SQL 在 Java 字符串里、node 里没有可用的 Java 解析器，正则只用来认 FOR UPDATE / FOR SHARE / status 条件 / UPDATE / LockOrder 这几个词，宁可多报（误报写"不适用（原因）"）',
  'check-checks.mjs': '测试文件的白名单检查是早于本条的手写词法（lex）+ 正则，规则只认一种写法、宁可误报；ci.yml 已用 yaml 解析器、认正则用 typescript。lex 部分改成 TypeScript 编译器 API 记在项目索引第 9 节待办（PR #21 第 2 轮复审 🟢4）',
  'company-report.mjs': '不读源码：只用一个正则去掉 GITHUB_API_URL 末尾的斜杠，读的是环境变量里的网址',
  'check-coverage.mjs': '对照表是 JSON（JSON.parse）、报告是 JUnit XML；正则只用来认用例名里的 AC 编号、按行扫 Java / Kotlin / TS 测试源码里的跳过写法做静态兜底，真正的"跑过并通过"按测试报告核对',
  'check-nginx.mjs': 'Nginx 配置用按 Nginx 语法手写的分词器读（没有现成的 node 解析器）；正则只用在 web/tls.sh 上：它是 shell 脚本、Nginx 配置在 heredoc 里，没有可用的 shell 解析器，按行（去掉注释）找 http2 / quic 和不许写的指令名，宁可误报（第 4 轮）',
  'check-db-accounts.mjs': 'compose 用 yaml 解析器读；建账号脚本里的 SQL 是 MySQL 方言、没有可靠的 node 解析器，按分号拆句、空白规范化后正则只认 CREATE USER / GRANT 两种固定写法，认不出的一律报；找密码变量名用词边界正则在服务定义的 JSON 文本里搜',
  'check-images.mjs': 'Dockerfile 没有现成的解析器，FROM 行格式固定按行认；yml 里的 image: 也按行认、带变量的一律报错，宁可误报',
  'check-migrations.mjs': 'MySQL 方言的 SQL 在 node 里没有可靠的解析器；按语句规范化后用正则匹配白名单，认不出的语句一律拒，不靠解析器也不会放过',
  'check-ui-codes.mjs': '文案是 JSON（JSON.parse 读）；正则只用来在一句文案里按字母数字切词、认内部编号的样子（FL-Q21、O2、E-51 这类）；后端只按行取双引号字符串字面量（不解析 Java，注释 / 注解 / 日志行跳过，漏的是多行拼接里的日志续行这类，宁可多报）',
  'check-sys-text.mjs': '读的是 Java 源码（node 里没有可用的 Java 解析器）：按括号、字符串配平取调用参数，正则只用来认中文字符、字符串字面量和把连续的 X 并成一个；规则本身就是正则（web/sysText.json 里的整句模式），前端同样用它翻译',
  'check-project-index.mjs': '读的是 Markdown 表格里反引号包起来的路径和配置里的名单正则（项目索引.config.json 的 lists），按行处理即可，没有需要语法树的结构',
  'split-index.mjs': '读的是项目索引 Markdown 的标题行、表格行和小节（按行处理），拼的只是文件名和指向表的前缀匹配，没有需要语法树的结构',
  'precheck-outsource.mjs': '外包交付预检：读的是 git diff 的文本、Markdown 完成表、Java 测试源码（node 里没有可用的 Java 解析器），JS / TS 测试和 Java 共用一套先去掉注释和字符串再按行认的扫描；审计、放宽测试两项明说是启发式，查不到的写法列在文件头',
  'loadtest/guard.mjs': '压测守卫（第 8 批 B8-4）：正则读的是 ProductionGuard.java 里一行 NON_PROD 字符串常量（node 里没有 Java 解析器，读不到就返回 null、用例变红）、DOCKER_HOST 的值、compose 标签里的文件名，都不是要语法树的结构',
  'loadtest/report.mjs': '压测报告（第 8 批 B8-4）：正则只用来认 k6 汇总 JSON 里的指标名（http_req_duration{ep:…}），不读源码',
  'loadtest/run.mjs': '压测（第 8 批 B8-4）：正则只校验命令行参数（--duration 60s）、网址和接口路径里的 {占位符}，不读源码',
  'loadtest/seed.mjs': '压测造数（第 8 批 B8-4）：正则只做 SQL 字符串转义、日期格式、compose 标签里的文件名和命令行参数，不读源码',
  'scan-maven-osv.mjs': '不读源码：读的是 mvn dependency:list 的输出（每行一个 坐标:版本:范围，纯文本），正则只用来拆空白、认依赖范围、去掉结尾的 =，没有语法结构',
  'scan-log-leaks.mjs': '不读源码：扫的是运行日志（纯文本），正则只用来认证件号的样子（命令行给的）和去掉密钥的版本号前缀、结尾的 =，按行找，没有语法结构',
  'check-mainflow-locks.mjs': '读的是 bash 脚本（deploy/crm、scripts/*.sh），node 里没有可用的 shell 解析器：函数边界按顶格 name() { … } 认，分词是手写的小分词器（引号、$(、heredoc），正则只认函数头、main 的 case 行、变量赋值，认不出的写法宁可多报',
  'check-rejection-side-effects.mjs': '扫的是 Java 测试源码，node 里没有可用的 Java 解析器；按方法边界切段后用正则认写请求和断言，认不出的按"要核对副作用"处理，宁可误报',
};

/** 脚本源码里用到正则的位置（行号）：正则字面量、RegExp(…)、new RegExp(…) */
export function regexUses(name, src) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.JS);
  if (sf.parseDiagnostics?.length) return { error: ts.flattenDiagnosticMessageText(sf.parseDiagnostics[0].messageText, ' '), lines: [], outside: [] };
  const lines = [];
  const outside = [];
  const at = (n) => sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
  const visit = (n) => {
    const regexId = ts.isIdentifier(n) && n.text === 'RegExp';
    const matchCall = ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && ['match', 'matchAll', 'search'].includes(n.expression.name.text);
    if (n.kind === ts.SyntaxKind.RegularExpressionLiteral || regexId || matchCall) lines.push(at(n));
    if ((ts.isImportDeclaration(n) || ts.isExportDeclaration(n)) && n.moduleSpecifier && ts.isStringLiteral(n.moduleSpecifier) && n.moduleSpecifier.text.startsWith('../')) outside.push(at(n));
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return { error: null, lines: [...new Set(lines)], outside };
}

/** files：{ 路径: 内容 }；handScan：登记名单。返回问题清单 */
export function auditHandScan(files, handScan = HAND_SCAN) {
  const problems = [];
  const scripts = Object.keys(files).filter((f) => f.startsWith('scripts/') && f.endsWith('.mjs') && !f.endsWith('.test.mjs') && !f.split('/').includes('node_modules'));
  const used = {};
  for (const s of scripts) {
    const name = s.slice('scripts/'.length);
    const r = regexUses(name, files[s]);
    used[name] = r.lines.length > 0;
    if (r.error) problems.push(`${s}：解析不了（${r.error}），看不出用没用正则`);
    if (r.outside.length) problems.push(`${s}：第 ${r.outside.join('、')} 行 import 了 scripts/ 外面的本地模块，那里不在"先选解析器"的扫描范围里`);
    if (r.lines.length && !Object.hasOwn(handScan, name)) {
      problems.push(`${s}：用了正则（第 ${r.lines.slice(0, 5).join('、')} 行）却没在 check-checks.mjs 的 HAND_SCAN 登记理由；读源码先选解析器（JS/TS 用 typescript、YAML 用 yaml）`);
    }
  }
  for (const [name, why] of Object.entries(handScan)) {
    if (!(name in used)) problems.push(`HAND_SCAN 里的 ${name} 已经不存在了，删掉这一行`);
    else if (!used[name]) problems.push(`HAND_SCAN 里的 ${name} 已经不用正则了，删掉这一行`);
    if (typeof why !== 'string' || [...why.trim()].length < 10) problems.push(`HAND_SCAN 里 ${name} 的理由要写清楚（至少 10 个字）`);
  }
  return problems;
}

export const MARK = '绕过：';
export const RUN_LINE = 'scripts/node-junit.sh reports scripts/*.test.mjs';
/** check-checks 自己那一步（PR #15 运维安全审查 🟢2：和跑测试那一步同一套白名单） */
export const SELF_LINE = 'node scripts/check-checks.mjs';
const STEPS = [
  [RUN_LINE, '跑检查脚本测试的那一步', '检查脚本的测试没在 CI 跑'],
  [SELF_LINE, '跑 check-checks 的那一步', '这个检查自己没在 CI 跑'],
];
/** scripts/node-junit.sh 去掉注释、空行、首尾空白后的样子 */
export const RUNNER = [
  'set -euo pipefail',
  'out=$1',
  'shift',
  'mkdir -p "$out"',
  'fail=0',
  'for f in "$@"; do',
  `name=$(node -e 'process.stdout.write(encodeURIComponent(process.argv[1]))' "$f")`,
  'node --test --test-reporter=spec --test-reporter-destination=stdout --test-reporter=junit --test-reporter-destination="$out/node~$name.xml" "$f" || fail=1',
  'done',
  'exit $fail',
];

const KW = /(?:^|[^\w$])(?:return|typeof|case|in|of|instanceof|new|delete|void|throw|yield|await|else|do)$/;

/**
 * 扫一遍 JS：code = 去掉注释（换成空格，换行留着）；bare = 在 code 的基础上把字符串、模板字符串、正则字面量的内容也换成空格（引号、斜杠留着）。
 * 两个都和原文一样长，位置一一对应。
 */
export function lex(src) {
  const code = src.split('');
  const bare = src.split('');
  const blank = (arr, from, to) => {
    for (let k = from; k < to; k++) if (arr[k] !== '\n') arr[k] = ' ';
  };
  let i = 0;
  let last = ''; // 上一个有意义的字符（判断 / 是除号还是正则）
  const stack = []; // 模板字符串里的 ${ … }：记下大括号深度
  while (i < src.length) {
    const c = src[i];
    const n = src[i + 1];
    if (c === '/' && n === '/') {
      let j = i;
      while (j < src.length && src[j] !== '\n') j++;
      blank(code, i, j);
      blank(bare, i, j);
      i = j;
      continue;
    }
    if (c === '/' && n === '*') {
      const e = src.indexOf('*/', i + 2);
      const j = e < 0 ? src.length : e + 2;
      blank(code, i, j);
      blank(bare, i, j);
      i = j;
      continue;
    }
    if (c === "'" || c === '"') {
      let j = i + 1;
      while (j < src.length && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      blank(bare, i + 1, Math.min(j, src.length));
      i = j + 1;
      last = c;
      continue;
    }
    if (c === '`' || (c === '}' && stack.length && stack[stack.length - 1] === 0)) {
      // 模板字符串（或者 ${ … } 结束后回到模板字符串里）：到下一个 ` 或 ${
      if (c === '}') stack.pop();
      let j = i + 1;
      while (j < src.length && src[j] !== '`' && !(src[j] === '$' && src[j + 1] === '{')) j += src[j] === '\\' ? 2 : 1;
      blank(bare, i + 1, Math.min(j, src.length));
      if (src[j] === '$') {
        stack.push(0);
        i = j + 2;
        last = '{';
        continue;
      }
      i = j + 1;
      last = '`';
      continue;
    }
    if (c === '{' && stack.length) stack[stack.length - 1]++;
    if (c === '}' && stack.length) stack[stack.length - 1]--;
    if (c === '/') {
      const before = src.slice(0, i).replace(/\s+$/, '');
      if (last === '' || '(,=:[!&|?{};+-*%<>~^'.includes(last) || KW.test(before.slice(-12))) {
        let j = i + 1;
        let cls = false;
        while (j < src.length && src[j] !== '\n') {
          if (src[j] === '\\') {
            j += 2;
            continue;
          }
          if (src[j] === '[') cls = true;
          else if (src[j] === ']') cls = false;
          else if (src[j] === '/' && !cls) break;
          j++;
        }
        blank(bare, i + 1, j);
        i = j + 1;
        while (i < src.length && /[a-z]/.test(src[i])) i++;
        last = '/';
        continue;
      }
    }
    if (!/\s/.test(c)) last = c;
    i++;
  }
  return { code: code.join(''), bare: bare.join('') };
}

/** 去注释（给别的脚本和测试用） */
export const stripJsComments = (src) => lex(src).code;
/** 去注释、挖掉字符串内容 */
export const blankStrings = (src) => lex(src).bare;

/** 从 open（一个开括号的位置）找配对的闭括号（在 bare 上找，字符串、正则、注释都挖掉了） */
export function matchBracket(bare, open) {
  const pairs = { '(': ')', '[': ']', '{': '}' };
  const stack = [];
  for (let k = open; k < bare.length; k++) {
    const ch = bare[k];
    if (pairs[ch]) stack.push(pairs[ch]);
    else if (ch === ')' || ch === ']' || ch === '}') {
      if (stack.pop() !== ch) return -1;
      if (!stack.length) return k;
    }
  }
  return -1;
}

/** 按顶层逗号切参数（start、end 是括号里面的范围） */
function splitArgs(bare, start, end) {
  const out = [];
  let depth = 0;
  let from = start;
  for (let k = start; k < end; k++) {
    const ch = bare[k];
    if ('([{'.includes(ch)) depth++;
    else if (')]}'.includes(ch)) depth--;
    else if (ch === ',' && depth === 0) {
      out.push([from, k]);
      from = k + 1;
    }
  }
  if (bare.slice(from, end).trim()) out.push([from, end]);
  return out;
}

/** 文件里顶格的 test / it 调用：{ mods, name, args: [[s, e]…], start, end, ok }（在 bare 上找，字符串里的不算） */
export function topLevelTests(src) {
  const { code, bare } = lex(src);
  const out = [];
  for (const m of bare.matchAll(/^(test|it)((?:\s*\.\s*\w+)*)\s*\(/gm)) {
    const open = m.index + m[0].length - 1;
    const close = matchBracket(bare, open);
    if (close < 0) continue;
    const args = splitArgs(bare, open + 1, close);
    const first = args[0] ? code.slice(args[0][0], args[0][1]).trim() : '';
    const lit = first.match(/^(['"])(.*)\1$/s) || first.match(/^`([^`$]*)`$/s);
    out.push({ kind: m[1], mods: m[2].replace(/\s/g, ''), name: lit ? lit[lit.length - 1] : null, args, start: m.index, end: close + 1 });
  }
  return { code, bare, tests: out };
}

const IMPORT_RE = /\bimport\s+((?:(?!\bimport\b)[^;])*?)\s+from\s+(['"])([^'"]+)\2/g;
/** 真的 import 语句（不在字符串、模板字符串里）：在行首，前面只有空白 */
const realImport = (m, code) => /(?:^|\n)[ \t]*$/.test(code.slice(Math.max(0, m.index - 200), m.index));

/** 从某个模块引进来的名字 */
function importsFrom(code, moduleRe) {
  const names = { def: [], named: [], star: [] };
  for (const m of code.matchAll(IMPORT_RE)) {
    if (!realImport(m, code) || !moduleRe.test(m[3])) continue;
    const spec = m[1];
    const braces = spec.match(/\{([\s\S]*)\}/);
    if (braces) for (const part of braces[1].split(',')) {
      const nm = part.trim().split(/\s+as\s+/).pop().trim();
      if (nm) names.named.push(nm);
    }
    const rest = spec.replace(/\{[\s\S]*\}/, '').replace(/,/g, ' ').trim();
    const star = rest.match(/\*\s+as\s+([\w$]+)/);
    if (star) names.star.push(star[1]);
    else if (/^[\w$]+$/.test(rest)) names.def.push(rest);
  }
  return names;
}

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const word = (n) => new RegExp(`(?<![\\w$.])${esc(n)}(?![\\w$])`);

/** 有没有真的断言：assert 名字的调用，参数（字符串、正则已挖掉）里有不是字面量的名字 */
export function hasRealAssert(bare, asserts) {
  const callees = [...asserts.callable].map((n) => `(?<![\\w$.])${esc(n)}\\s*\\(`).concat([...asserts.objects].map((n) => `(?<![\\w$.])${esc(n)}\\s*\\.\\s*[\\w$]+\\s*\\(`));
  if (!callees.length) return false;
  for (const m of bare.matchAll(new RegExp(callees.join('|'), 'g'))) {
    const open = m.index + m[0].length - 1;
    const close = matchBracket(bare, open);
    if (close < 0) continue;
    const args = bare.slice(open + 1, close);
    const ids = (args.match(/[A-Za-z_$][\w$]*/g) || []).filter((x) => !['true', 'false', 'null', 'undefined', 'NaN', 'Infinity'].includes(x));
    if (ids.length) return true;
  }
  return false;
}

/** 顶格的辅助函数 / 常量：{ name, text(code), bare } */
function topLevelDecls(code, bare) {
  const out = [];
  for (const m of bare.matchAll(/^(?:export\s+)?(?:async\s+)?function\s*\*?\s*([\w$]+)\s*\(/gm)) {
    const pOpen = m.index + m[0].length - 1;
    const pClose = matchBracket(bare, pOpen);
    const bOpen = pClose < 0 ? -1 : bare.indexOf('{', pClose);
    const bClose = bOpen < 0 ? -1 : matchBracket(bare, bOpen);
    if (bClose < 0) continue;
    out.push({ name: m[1], text: code.slice(m.index, bClose + 1), bare: bare.slice(m.index, bClose + 1) });
  }
  for (const m of bare.matchAll(/^(?:export\s+)?(?:const|let|var)\s+([\w$]+)\s*=/gm)) {
    let depth = 0;
    let k = m.index + m[0].length;
    for (; k < bare.length; k++) {
      const ch = bare[k];
      if ('([{'.includes(ch)) depth++;
      else if (')]}'.includes(ch)) depth--;
      else if (depth === 0 && (ch === ';' || (ch === '\n' && /^\S/.test(bare.slice(k + 1, k + 2))))) break;
    }
    out.push({ name: m[1], text: code.slice(m.index, k), bare: bare.slice(m.index, k) });
  }
  return out;
}

/** 一个检查脚本的测试文件有什么问题 */
export function auditTestFile(script, testSrc) {
  const problems = [];
  const { code, bare, tests } = topLevelTests(testSrc);
  const mine = importsFrom(code, new RegExp(`^\\./${esc(script)}$`));
  const imports = [...mine.def, ...mine.named, ...mine.star];
  if (!imports.length && !code.includes(script)) problems.push(`没有引用 ./${script}（测的不是这个脚本）`);
  const asserts = { callable: new Set(), objects: new Set() };
  const a = importsFrom(code, /^(?:node:)?assert(?:\/strict)?$/);
  for (const n of a.def) {
    asserts.callable.add(n);
    asserts.objects.add(n);
  }
  for (const n of a.named) asserts.callable.add(n);
  for (const n of a.star) asserts.objects.add(n);
  // const { deepEqual, ok } = assert;（顶格解构出来的也算）
  for (const m of bare.matchAll(/^(?:const|let|var)\s*\{([^}]*)\}\s*=\s*([\w$]+)\s*;?\s*$/gm)) {
    if (!asserts.objects.has(m[2])) continue;
    for (const part of m[1].split(',')) {
      const nm = part.split(':').pop().trim();
      if (/^[\w$]+$/.test(nm)) asserts.callable.add(nm);
    }
  }
  // ⑤ 整个文件
  if (/(?<![\w$])(?:test|it|describe|suite)\s*\.\s*only\b|\bonly\s*:/.test(bare)) problems.push('文件里有 .only / only:，会让别的用例不跑');
  if (/(?<![\w$])(?:describe|suite)\s*\.\s*(?:skip|todo)\b/.test(bare)) problems.push('文件里有 describe.skip / todo');
  if (/\b(?:const|let|var|function|class)\s+(?:test|it)\b|(?<![\w$.])(?:test|it)\s*=(?!=)|\bas\s+(?:test|it)\b/.test(bare)) problems.push('重新绑定了 test / it（只许从 node:test 引进来、不许换掉）');
  for (const m of code.matchAll(IMPORT_RE)) {
    if (realImport(m, code) && m[3] !== 'node:test' && /(?<![\w$])(?:test|it)(?![\w$])/.test(m[1].replace(/\bas\s+[\w$]+/g, ''))) problems.push(`test / it 只许从 node:test 引进来（这里从 ${m[3]}）`);
  }
  for (const n of asserts.objects) if (new RegExp(`(?<![\\w$.])${esc(n)}\\s*(?:\\.\\s*[\\w$]+|\\[[^\\]]*\\])\\s*=(?!=)`).test(bare)) problems.push(`改了断言 ${n} 的成员`);
  if (/\bprocess\s*\.\s*(?:exit|exitCode|reallyExit|abort|kill|on|once)\b/.test(bare)) problems.push('碰了 process.exit / exitCode / on / once / kill / abort');
  // 辅助函数
  const decls = topLevelDecls(code, bare);
  const usesScript = (d) => imports.some((n) => word(n).test(d.bare)) || d.text.includes(script);
  const helpersUsing = new Set(decls.filter(usesScript).map((d) => d.name));
  const helpersAsserting = new Set(decls.filter((d) => hasRealAssert(d.bare, asserts)).map((d) => d.name));
  const declByName = new Map(decls.map((d) => [d.name, d]));
  const calls = (b, n) => new RegExp(`(?<![\\w$.])${esc(n)}\\s*\\(`).test(b) || word(n).test(b);
  const marked = tests.filter((t) => t.name !== null && t.name.startsWith(MARK));
  if (!marked.length) {
    problems.push(`没有绕过组用例：要有顶格的 test('${MARK}…', () => { … })，写该被拦下的绕过写法并断言被拦下`);
    return problems;
  }
  for (const t of marked) {
    const why = [];
    if (t.mods) why.push(`test${t.mods} 不许（只许 test / it 本身）`);
    if (t.args.length !== 2) why.push('只许两个参数：名字和用例函数（不许传选项）');
    const fn = t.args[t.args.length - 1];
    const fnBare = fn ? bare.slice(fn[0], fn[1]) : '';
    const fnCode = fn ? code.slice(fn[0], fn[1]) : '';
    if (!/^\s*(?:async\s+)?\(\s*\)\s*=>/.test(fnBare)) why.push('用例函数只许是不带参数的箭头函数（() => / async () =>）');
    if (/skip|todo/i.test(fnCode)) why.push('用例体里出现了 skip / todo 字样（字符串里也算）');
    if (/(?<![\w$.])(?:test|it|describe|suite)\s*(?:\.\s*\w+\s*)?\(/.test(fnBare)) why.push('用例里不许再开子测试');
    const used = [...declByName.keys()].filter((n) => calls(fnBare, n));
    if (used.some((n) => /skip|todo/i.test(declByName.get(n).text))) why.push('用到的辅助函数里出现了 skip / todo 字样');
    const reaches = imports.some((n) => word(n).test(fnBare)) || fnCode.includes(script) || used.some((n) => helpersUsing.has(n));
    if (!reaches) why.push('用例体里没调被测脚本');
    if (!hasRealAssert(fnBare, asserts) && !used.some((n) => helpersAsserting.has(n))) why.push('没有真的断言（node:assert 的调用，参数里要有变量或调用）');
    if (why.length) problems.push(`绕过组用例「${t.name}」不算：${why.join('；')}`);
  }
  return problems;
}

/** 这两步所在的 job 只许有这些键（PR #16 测试审查 🟡1：if、continue-on-error、defaults、container 之类都不许） */
export const JOB_KEYS = ['name', 'runs-on', 'timeout-minutes', 'permissions', 'steps', 'env', 'needs'];

/** 整个文档里的每个键（递归）：[键, 路径] */
function allKeys(node, path, out) {
  if (Array.isArray(node)) node.forEach((x, i) => allKeys(x, `${path}[${i}]`, out));
  else if (node && typeof node === 'object') {
    for (const [k, v] of Object.entries(node)) {
      out.push([k, `${path}.${k}`]);
      allKeys(v, `${path}.${k}`, out);
    }
  }
  return out;
}

/**
 * CI 那一步、那个 job、整个 ci.yml、node-junit.sh：白名单。
 * ci.yml 用 YAML 解析器读（PR #16 测试审查 🟡1：以前用正则认键名，带引号的 "if"、'continue-on-error'、"shell"、合并键 << 都认不出）：
 * 引号、流式写法 { … }、锚点 / 别名都由解析器还原成真正的键；合并键 << 不展开、直接报；重复的键解析器报错。
 */
export function auditCi(ci, runner) {
  const problems = [];
  let doc = null;
  try {
    doc = YAML.parse(ci, { merge: false, uniqueKeys: true });
  } catch (e) {
    problems.push(`ci.yml 解析不了：${String(e.message).split('\n')[0]}`);
  }
  if (doc && typeof doc === 'object') {
    for (const [k, path] of allKeys(doc, '', [])) {
      if (k === '<<') problems.push(`ci.yml 不许用合并键 <<（${path}）：合进来的键这里看不出来`);
      if (k === 'defaults') problems.push(`ci.yml 不许有 defaults（${path}）：能把所有 run 换成别的 shell`);
    }
    const jobs = doc.jobs && typeof doc.jobs === 'object' ? doc.jobs : {};
    const stepsOf = (job) => (job && Array.isArray(job.steps) ? job.steps : []);
    for (const [jn, job] of Object.entries(jobs)) {
      stepsOf(job).forEach((st, i) => {
        if (st && typeof st === 'object' && 'shell' in st) problems.push(`ci.yml 的步骤不许写 shell（jobs.${jn}.steps[${i}]）：能把命令换成别的`);
      });
    }
    for (const [want, what, missing] of STEPS) {
      let found = null;
      for (const [jn, job] of Object.entries(jobs)) {
        for (const st of stepsOf(job)) if (!found && st && typeof st.run === 'string' && st.run.includes(want)) found = [jn, job, st];
      }
      if (!found) {
        problems.push(`ci.yml 里没有跑 ${want} 的那一步（${missing}）`);
        continue;
      }
      const [jn, job, st] = found;
      const extra = Object.keys(st).filter((k) => !['name', 'run'].includes(k));
      if (extra.length) problems.push(`ci.yml ${what}只许有 name、run（多了 ${extra.join('、')}）`);
      const body = st.run.split('\n').map((l) => l.trim()).filter(Boolean);
      if (body.length !== 1 || body[0] !== want) problems.push(`ci.yml ${what} run 只许是这一行：${want}（现在是 ${JSON.stringify(body)}）`);
      const badJob = Object.keys(job).filter((k) => !JOB_KEYS.includes(k));
      if (badJob.length) problems.push(`job ${jn} 只许有 ${JOB_KEYS.join('、')}（多了 ${badJob.join('、')}：会让这一步不跑、失败不算或换了环境）`);
      if (/GITHUB_ENV|GITHUB_PATH/.test(JSON.stringify(job))) problems.push(`job ${jn} 里写了 GITHUB_ENV / GITHUB_PATH（能给后面的步骤塞环境变量）`);
      const needs = jobs['ci-ok']?.needs;
      const list = Array.isArray(needs) ? needs : needs == null ? [] : [needs];
      if (!list.includes(jn)) problems.push(`ci-ok 的 needs 里没有 ${jn}`);
    }
  }
  if (/NODE_OPTIONS/.test(ci)) problems.push('ci.yml 里出现了 NODE_OPTIONS（能给 node --test 塞 --test-skip-pattern 之类）');
  const exec = runner.split('\n').map((l) => l.trim()).filter((l) => l && !l.startsWith('#'));
  if (exec.length !== RUNNER.length || exec.some((l, k) => l !== RUNNER[k])) {
    const k = exec.findIndex((l, n) => l !== RUNNER[n]);
    problems.push(`scripts/node-junit.sh 去掉注释和空行后要和 check-checks.mjs 里的 RUNNER 一字不差（第 ${k < 0 ? RUNNER.length + 1 : k + 1} 行起不一样：${JSON.stringify(exec[k] ?? '（没有了）')}）`);
  }
  // 两步在同一个 job 时，job 的问题只报一次
  return [...new Set(problems)];
}

/** files：{ 路径: 内容 }（scripts/ 下的文件）；handScan：先选解析器的登记名单（真仓库传 HAND_SCAN，单元测试按需传）；返回问题清单 */
export function auditChecks(files, ci, runner, handScan = {}) {
  const problems = [];
  const scripts = Object.keys(files).filter((f) => /^scripts\/check-[^/]+\.mjs$/.test(f) && !f.endsWith('.test.mjs')).sort();
  for (const s of scripts) {
    const name = s.slice('scripts/'.length);
    const test = s.replace(/\.mjs$/, '.test.mjs');
    if (!(test in files)) {
      problems.push(`${s}：没有 ${test}`);
      continue;
    }
    for (const p of auditTestFile(name, files[test])) problems.push(`${test}：${p}`);
  }
  for (const p of auditCi(ci, runner)) problems.push(p);
  for (const p of auditHandScan(files, handScan)) problems.push(p);
  return problems;
}

/** 真仓库 */
export function auditRepo(root) {
  const files = {};
  const walk = (rel) => {
    for (const f of readdirSync(join(root, rel), { withFileTypes: true })) {
      if (f.name === 'node_modules') continue;
      const p = `${rel}/${f.name}`;
      if (f.isDirectory()) walk(p);
      else if (f.name.endsWith('.mjs')) files[p] = readFileSync(join(root, p), 'utf8');
    }
  };
  walk('scripts');
  const ci = existsSync(join(root, '.github/workflows/ci.yml')) ? readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8') : '';
  const runner = existsSync(join(root, 'scripts/node-junit.sh')) ? readFileSync(join(root, 'scripts/node-junit.sh'), 'utf8') : '';
  return auditChecks(files, ci, runner, HAND_SCAN);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const p = auditRepo(process.cwd());
  if (p.length) {
    console.error(`检查脚本的绕过组检查没有通过（${p.length} 处）：\n- ${p.join('\n- ')}`);
    process.exit(1);
  }
  console.log('检查脚本的绕过组检查通过：每个 scripts/check-*.mjs 都有测试和有效的绕过组用例，CI 照常跑');
}
