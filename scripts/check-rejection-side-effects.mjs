#!/usr/bin/env node
// 机器检查：Java 测试里每一处"写操作被拒"之后，都要核对副作用（PR #12 测试审查 🟢1；同类第 2 次 → C165 ③ 改成机器检查）。
// 第 1 次：PR #10 审查"被拒的用例只断言了状态码"（写进了项目地图第 22 条做法、deploy/crm.test.mjs 有 node 版的机器检查）；
// 第 2 次：PR #12 RoleAdminTest 的 SUPER_ADMIN_ONLY、ROLE_INVALID 被拒后只核了状态，没核审计条数和对方的会话。
//
// 规则（按每一处被拒判断，不按整条用例）：
//   ① "写操作被拒"= 一条语句里有写请求（postJson( 或 perform(post|put|delete|patch(），而且断言了 4xx 状态或 jsonPath("$.code")（错误码只在出错时有）；
//   ② 从它之后到"下一次成功的写请求"（同一条语句里有写请求和 status().isOk()）或用例结尾，中间必须有 assertThat(（核状态、会话、邮件、限次键……）；
//      在用例里定义的 `Runnable 名字 = () -> { … };` 被 `名字.run()` 调用时，把它的内容算进去；
//   ③ 员工、角色的写接口（/api/admin/staff、/api/admin/roles，都是 XT-01 ★、记高危审计）被拒：这一段里还必须核对审计（出现 audit）；
//   ④ 只读的 POST（/api/admin/auth/invite/check）不算写请求；
//   先去掉注释再找：注释里写了 assertThat / audit 不算核对过。
// 用法：node scripts/check-rejection-side-effects.mjs [目录…]（默认扫 crm-app/src/test、mt-gateway/src/test）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const READ_ONLY_POST = /\/api\/admin\/auth\/invite\/check/;
const WRITE = /\bpostJson\(|\bperform\(\s*(?:[\w.]*\.)?(?:post|put|delete|patch)\(/;
const REJECT = /status\(\)\.(?:is4xxClientError|isBadRequest|isUnauthorized|isForbidden|isNotFound|isConflict|isGone|isUnprocessableEntity|isTooManyRequests)\(\)|jsonPath\(\s*"\$\.code"\s*\)/;
const OK = /status\(\)\.isOk\(\)/;
const HIGH_RISK = /\/api\/admin\/(?:staff|roles)\b/;

/** 去掉 /* *\/ 块注释和 // 行注释（字符串里的 "http://" 不算：// 前面是冒号或引号的不当注释） */
export function stripComments(src) {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:"\w])\/\/.*$/gm, '$1');
}

/** 一个 Java 测试文件里没核副作用的被拒写操作：[{ test, line }] */
export function uncheckedRejections(src) {
  const out = [];
  const methods = stripComments(src).split(/@Test\b/).slice(1);
  for (const m of methods) {
    const name = (m.match(/void\s+([\p{L}\p{N}_]+)\s*\(/u) || [])[1] ?? '?';
    const helpers = new Map([...m.matchAll(/Runnable\s+(\w+)\s*=\s*\(\)\s*->\s*\{([\s\S]*?)\n\s*\};/g)].map((h) => [h[1], h[2]]));
    const stmts = m.split(/;\s*\n/);
    stmts.forEach((st, i) => {
      if (!WRITE.test(st) || READ_ONLY_POST.test(st) || !REJECT.test(st)) return;
      let seg = '';
      for (let j = i + 1; j < stmts.length; j++) {
        if (WRITE.test(stmts[j]) && OK.test(stmts[j])) break;
        seg += stmts[j] + ';\n';
      }
      for (const [h, body] of helpers) if (seg.includes(`${h}.run()`)) seg += body;
      const line = st.trim().replace(/\s+/g, ' ').slice(0, 100);
      if (!/\bassertThat\(/.test(seg)) out.push({ test: name, line, why: '被拒之后、下一次成功的写请求之前没有 assertThat 核对副作用' });
      else if (HIGH_RISK.test(st) && !/audit/i.test(seg)) out.push({ test: name, line, why: '员工、角色的写接口被拒后没核对审计' });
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
    else if (p.endsWith('Test.java')) out.push(p);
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
