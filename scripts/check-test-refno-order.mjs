#!/usr/bin/env node
// 测试 SQL 不许按字符串给关联号 ref_no 排序（crm-refno-sort#1；C165 ③：同类第 2 次——
//   ① #122 CI：ReconMt5Test.diffs() ORDER BY ref_no，关联号是"成交号:IB id"，IB id 跨位数（998、999、1001）时按字符串排顺序会乱，改成按数字排；
//   ② #228 复审 🟡4：同一个文件 DEAL_MISSING 那句又是 ORDER BY ref_no，本机实测随机变红。第 2 次改成这个机器检查）。CI basic 跑：
//   node scripts/check-test-refno-order.mjs
//
// 规则：crm-app/src/test 下的 .java、e2e/ 下的 .ts 等（同 check-test-sql-type.mjs）里每一条 SQL（字符串字面量和 + 拼接、同文件常量、
//   String.format 的 %s、文本块、e2e 模板字面量都连起来，用 check-test-sql-type.mjs 的 javaStatements / tsStatements），
//   每个 ORDER BY（含子查询、GROUP_CONCAT(… ORDER BY …) 里的）的每一个排序项：用到了 ref_no 列，却没有转成数字
//   （项里没有 UNSIGNED / SIGNED / DECIMAL / INTEGER 这几个词、也没有 + - * / 运算）→ 报。
//   ref_no 只有 recon_diff 一张表有（V25），MT5 那一方的关联号是"成交号:IB id"、带冒号，按字符串排时 IB id 位数不同顺序就乱；
//   别的方的关联号（事件号、单号）按字符串排虽然不出错，也一样按这条写（写死的期望顺序在测试里不许靠字符串排序碰运气）。
//   改法照 ReconMt5Test.diffs()：ORDER BY CAST(SUBSTRING_INDEX(ref_no, ':', 1) AS UNSIGNED), CAST(IF(LOCATE(':', ref_no) > 0, SUBSTRING_INDEX(ref_no, ':', -1), '0') AS UNSIGNED)
//   SQL 文本按 check-test-sql-type.mjs 的 sqlTokens 读：注释、引号里的字面量不算，反引号、大小写、表别名（r.ref_no）都认。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs 的"绕过："用例）：大写、反引号、表别名、ASC / DESC、BINARY / COLLATE、只套字符串函数（SUBSTRING_INDEX、LOWER、CONCAT）
//     不转数字、拆在几段字面量和同文件常量里、String.format 的 %s、文本块、子查询和 GROUP_CONCAT 里的 ORDER BY、e2e 模板字面量。
//   按位置排：语句里任何地方出现 ref_no，ORDER BY 里就不许有纯数字位置（ORDER BY 2、2 DESC；#237 审查 🟡1）——第几列是 ref_no 脚本数不准（SELECT *、子查询），一律改成写列名。
//   拦不了（只能靠审查）：语句里不出现 ref_no 字样的按位置排（SELECT * … ORDER BY 2）、按 SELECT 里起的别名排（SELECT ref_no AS r … ORDER BY r）、
//     列名是变量或别的文件的常量拼出来的、项里随便带个 + 0 以外的无关运算也算"转了数字"、不经过 SQL 的排序（Java 里 sort 字符串）、
//     main 代码里的排序（页面显示顺序，不在本检查里）。
// 用法：node scripts/check-test-refno-order.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { javaStatements, sqlTokens, tsStatements } from './check-test-sql-type.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const TS_EXTS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'];
const NUMERIC = new Set(['unsigned', 'signed', 'decimal', 'integer']);
const ARITH = new Set(['+', '-', '*', '/']);
/** ORDER BY 子句到这些词（同一层）就完了 */
const END_WORDS = new Set(['limit', 'offset', 'for', 'lock', 'union', 'separator', 'into', 'window', 'intersect', 'except']);
export const HINT = "改成按数字排（同 ReconMt5Test.diffs()）：CAST(SUBSTRING_INDEX(ref_no, ':', 1) AS UNSIGNED), CAST(IF(LOCATE(':', ref_no) > 0, SUBSTRING_INDEX(ref_no, ':', -1), '0') AS UNSIGNED)";

/** 排序项是不是纯数字位置（ORDER BY 2、ORDER BY 2 DESC） */
function positional(item) {
  const xs = item.length > 1 && (item[item.length - 1].w === 'asc' || item[item.length - 1].w === 'desc') ? item.slice(0, -1) : item;
  if (xs.length !== 1 || typeof xs[0].w !== 'string' || !xs[0].w) return false;
  for (const ch of xs[0].w) if (ch < '0' || ch > '9') return false;
  return true;
}

/**
 * 一段 SQL 里按字符串排 ref_no 的排序项（每项是记号数组），空 = 没问题。
 * 语句里任何地方出现 ref_no 时，按位置排（ORDER BY 2）也算（#237 审查 🟡1：第几列是不是 ref_no 脚本看不出，干脆不许）。
 */
export function stringRefSorts(sql) {
  const toks = sqlTokens(sql);
  const out = [];
  const stmtHasRef = toks.some((t) => t.w === 'ref_no');
  for (let i = 0; i + 1 < toks.length; i++) {
    if (toks[i].w !== 'order' || toks[i + 1].w !== 'by') continue;
    let item = [];
    const flush = () => {
      const usesRef = item.some((t) => t.w === 'ref_no');
      const numeric = item.some((t) => NUMERIC.has(t.w) || ARITH.has(t.op));
      if ((usesRef && !numeric) || (stmtHasRef && positional(item))) out.push(item);
      item = [];
    };
    let depth = 0;
    let j = i + 2;
    for (; j < toks.length; j++) {
      const t = toks[j];
      if (t.op === '(') depth++;
      else if (t.op === ')') {
        if (depth === 0) break;
        depth--;
      } else if (depth === 0 && (t.op === ';' || (t.w !== undefined && END_WORDS.has(t.w)))) break;
      else if (depth === 0 && t.op === ',') {
        flush();
        continue;
      }
      item.push(t);
    }
    flush();
  }
  return out;
}

/** 一个文件（相对路径、源码）的问题 */
export function checkFile(name, src) {
  let items;
  if (name.endsWith('.java')) items = javaStatements(src);
  else {
    const r = tsStatements(name, src);
    if (r.error) return [r.error];
    items = r.items;
  }
  const out = [];
  for (const s of items) {
    if (s.sql === null || s.sql === undefined) continue;
    const bad = stringRefSorts(s.sql);
    if (bad.length) out.push(`${name}:${s.line}：ORDER BY 按字符串排关联号 ref_no，或者语句里有 ref_no 却按列的位置排（"成交号:IB id"里 IB id 位数不同顺序会乱，用例随机变红；按位置排看不出排的是不是它）；${HINT}；按位置排的改成写列名`);
  }
  return out;
}

function walk(dir, pred, acc = []) {
  for (const f of readdirSync(dir)) {
    if (f === 'node_modules') continue;
    const p = join(dir, f);
    if (statSync(p).isDirectory()) walk(p, pred, acc);
    else if (pred(p)) acc.push(p);
  }
  return acc;
}

export function checkRepo(root = ROOT) {
  const java = join(root, 'crm-app/src/test');
  const e2e = join(root, 'e2e');
  if (!existsSync(java)) return ['找不到 crm-app/src/test/'];
  if (!existsSync(e2e)) return ['找不到 e2e/'];
  const files = [...walk(java, (p) => p.endsWith('.java')), ...walk(e2e, (p) => TS_EXTS.some((x) => p.endsWith(x)))];
  const problems = [];
  for (const f of files.sort()) problems.push(...checkFile(relative(root, f).split('\\').join('/'), readFileSync(f, 'utf8')));
  return problems;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const problems = checkRepo();
  if (problems.length) {
    console.error(`测试 SQL 按字符串排关联号，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('测试 SQL 里给关联号 ref_no 排序的都转成了数字');
}
