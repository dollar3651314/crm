#!/usr/bin/env node
// 敏感字段行为扫描（SensitiveExitScanTest，#122 复审 🔴R2）的登记表只许变短。CI basic 跑：
//   node scripts/check-scan-registry.mjs --base-ref origin/staging
// 读 crm-app/src/test/resources/sensitive-exit-scan.json 的两张表：
//   unscanned：没扫的后台 GET 接口 → 理由；allow：「角色 权限点 GET 路径」→ 该角色缺这个权限点也该看到的理由。
// 规则：两张表都是 { 键: 至少 10 个字的理由 }；和 --base-ref 上同一个文件比，两张表的键都只许删不许加（改字等于删一行加一行，也报）。
//   base 上还没有这个文件就当第一次引入（只查格式）；--base-ref 必须给、取不到这个 ref 直接失败。
//   "键是不是现有接口、填得了的有没有删掉"由 Java 测试运行时查（它拿得到 Spring 的路由表）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：unscanned 或 allow 加一行、改一行的字、理由太短、表不是对象、文件读不了。
//   拦不了（靠审查）：先在一个 PR 删掉整个文件合进 staging、下一个 PR 再加回更长的（base 上没有就当第一次引入）；改 Java 测试的扫描逻辑让泄露不再被认出来（扫描器的反例在 SensitiveExitScanTest.扫描自测）。
import { readFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const FILE = 'crm-app/src/test/resources/sensitive-exit-scan.json';
export const TABLES = ['unscanned', 'allow'];
const REASON_MIN = 10;
const ROOT = resolve(fileURLToPath(import.meta.url), '../..');

/** 格式：两张表都是对象，理由至少 10 个字 */
export function shape(reg) {
  const bad = [];
  for (const t of TABLES) {
    const m = reg?.[t];
    if (typeof m !== 'object' || m === null || Array.isArray(m)) {
      bad.push(`${t} 要是 { 键: 理由 }`);
      continue;
    }
    for (const [k, why] of Object.entries(m)) if (typeof why !== 'string' || [...why.trim()].length < REASON_MIN) bad.push(`${t} 里的 ${k} 理由不到 ${REASON_MIN} 个字`);
  }
  return bad;
}

/** 只许删不许加：head 每张表的键都要在 base 同一张表里 */
export function shrinkOnly(head, base) {
  if (base === null) return [];
  const bad = [];
  for (const t of TABLES) {
    const b = base?.[t] ?? {};
    for (const k of Object.keys(head?.[t] ?? {})) if (!Object.prototype.hasOwnProperty.call(b, k)) bad.push(`${t} 多了一条 ${k}（和 base 比只许删不许加；要加先报主会话）`);
  }
  return bad;
}

export function checkRepo(baseRef, root = ROOT) {
  if (!baseRef) return ['要给 --base-ref（和哪个分支上的登记表比"只许删不许加"）'];
  let head;
  try {
    head = JSON.parse(readFileSync(join(root, FILE), 'utf8'));
  } catch (e) {
    return [`读不了 ${FILE}（${e.message}）`];
  }
  const bad = shape(head);
  try {
    execFileSync('git', ['rev-parse', '--verify', `${baseRef}^{commit}`], { cwd: root, stdio: 'pipe' });
  } catch {
    return [...bad, `取不到 ${baseRef}（先 git fetch）`];
  }
  let base = null;
  try {
    base = JSON.parse(execFileSync('git', ['show', `${baseRef}:${FILE}`], { cwd: root, stdio: 'pipe' }).toString());
  } catch {
    console.log(`${baseRef} 上还没有 ${FILE}，当第一次引入（unscanned ${Object.keys(head.unscanned ?? {}).length} 条、allow ${Object.keys(head.allow ?? {}).length} 条）`);
  }
  return [...bad, ...shrinkOnly(head, base)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const i = process.argv.indexOf('--base-ref');
  const found = checkRepo(i > 0 ? process.argv[i + 1] : null);
  if (found.length) {
    console.error(`敏感字段行为扫描的登记表，${found.length} 处：\n  ${found.join('\n  ')}`);
    process.exit(1);
  }
  console.log('敏感字段行为扫描的登记表没有变多');
}
