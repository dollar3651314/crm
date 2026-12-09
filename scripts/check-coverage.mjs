#!/usr/bin/env node
// 验收对照表检查（技术方案 12.2，说明书 39 章 AC-39-02；开发计划 05 第 3 节）。不依赖任何库。CI basic 跑。
// 用法：node scripts/check-coverage.mjs [对照表路径] [--base 基准对照表路径]
//   --base：origin/staging 上的同一张表（CI 用 git show 取出来）。给了才查"只能往前走"；没给时打印一行提示。
// 做什么：
//   ① 格式：AC 编号唯一、格式 AC-NN-xx；batch 是 0～8 或 null（null 必须写 void 原因）；路径编号唯一、类型是 主路径 / 分支 / 出错、指向存在的 AC。
//      总数钉死：449 条 AC（446 条归批 + 3 条作废）、145 条路径（主路径 17 / 分支 34 / 出错 94）、17 条主路径的编号、5 条替代路径的 AC。
//   ② 用例存在：tests 里的每个文件都在测试目录（路径含 /src/test/、文件名含 .test.、或在 e2e/tests/ 下），
//      而且 AC 编号出现在用例名里（Java 的 @DisplayName / @Tag，JS 的 test() / it() / describe() 标题），不然不算"存在的自动化用例"。
//      静态扫：用例文件里出现"推断实现"的命令（见 INFERRED_COMMANDS），对应的 AC 必须标 dependsOnInferred。
//   ③ 统计分三栏：无条件（有用例、不依赖推断）/ 有条件（有用例、依赖推断）/ 没覆盖。主数字（已自动化 x / 145、AC 覆盖）只算无条件。
//   ④ 门禁①：delivered 里的批次，主路径和替代路径对应的 AC 都要有存在的自动化用例（有条件的也算，但单独列出来），不能标人工。
//   ⑤ 门禁②：readyForAcceptance 必须是 delivered 的子集；这些批次每条 AC 都要有归属（自动化用例或"人工：原因"）；
//      依赖推断的列成"Q6 之前只算有条件通过"清单。
//   ⑥ 只能往前走（和 --base 比）：delivered、readyForAcceptance 不能少；已交付批次里的 AC 不能换批。
// 退出码：有问题 1，没有 0。
import { existsSync, readFileSync } from 'node:fs';
import { join, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const TYPES = ['主路径', '分支', '出错'];

/** 钉死的总数（开发计划 05 第 1、2 节；agents main f24e7f0）。改需求才会变，变了要同时改这里和测试。 */
export const PINNED = {
  acs: 449,
  live: 446,
  void: 3,
  paths: 145,
  byType: { 主路径: 17, 分支: 34, 出错: 94 },
  mainPaths: ['W①-1', 'W②-1', 'W③-1', 'W④-1', 'W⑤-1', 'W⑥-1', 'W⑦-1', 'W⑧-1', 'W⑨-1', 'W⑩-1', 'W⑪-1', 'W⑫-1', 'W⑬-1', 'W⑭-1', 'W⑮-1', 'W⑯-1', 'W⑰-1'],
  altPathAcs: ['AC-04-51', 'AC-06-02', 'AC-06-04', 'AC-06-05', 'AC-08-02'],
};

/** mt5-sim 里"推断实现"的命令（和 mt5-sim MarkerFilter.INFERRED 一致，测试会对一遍；group/get 带 group 参数时也是推断，静态扫不出参数，整条算）。 */
export const INFERRED_COMMANDS = [
  'group/total', 'group/next', 'symbol/total', 'symbol/next', 'symbol/get_group',
  'user/logins', 'user/get_batch', 'user/account/get_batch', 'deal/get_batch', 'group/get',
];

/** 文件在测试目录里吗 */
export function isTestFile(p) {
  return /(^|\/)src\/test\//.test(p) || /\.test\.[^/]+$/.test(p) || /^e2e\/tests\//.test(p);
}

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** AC 编号是否出现在用例名里（不是随便出现在注释、字符串里） */
export function inTestName(text, id) {
  const q = `["'\`]`;
  const re = [
    new RegExp(`@DisplayName\\(\\s*"[^"\\n]*${esc(id)}`),
    new RegExp(`@Tag\\(\\s*"${esc(id)}"`),
    new RegExp(`\\b(?:test|it|describe)(?:\\.(?:only|skip|serial|describe|fixme|fail|slow))*\\(\\s*${q}[^"'\`\\n]*${esc(id)}`),
  ];
  return re.some((r) => r.test(text));
}

/**
 * 检查一份对照表。
 * opts.readFile(path) 返回文件内容或 null（测试可以替换）；opts.base = 基准表（origin/staging）；opts.pinned = false 时不查钉死的总数（测试用小表）。
 * 返回 { problems, report }
 */
export function check(table, opts = {}) {
  const readFile = opts.readFile || ((p) => (existsSync(join(ROOT, p)) ? readFileSync(join(ROOT, p), 'utf8') : null));
  const pinned = opts.pinned !== false;
  const problems = [];
  const report = [];
  const acs = new Map();
  for (const a of table.acs || []) {
    if (!/^AC-\d{2}-\d{2}$/.test(a.id)) problems.push(`AC 编号格式不对：${a.id}`);
    if (acs.has(a.id)) problems.push(`AC 编号重复：${a.id}`);
    acs.set(a.id, a);
    if (a.batch === null) {
      if (!a.void) problems.push(`${a.id} 没有归批，也没写作废原因`);
    } else if (!Number.isInteger(a.batch) || a.batch < 0 || a.batch > 8) problems.push(`${a.id} 的 batch 不对：${a.batch}`);
    if (!['P0', 'P1', 'P2'].includes(a.priority) && !a.void) problems.push(`${a.id} 的优先级不对：${a.priority}`);
    if (!Array.isArray(a.tests)) problems.push(`${a.id} 的 tests 要是数组`);
    a._auto = false;
    for (const t of a.tests || []) {
      if (!isTestFile(t)) {
        problems.push(`${a.id} 指向的不是测试目录里的文件：${t}`);
        continue;
      }
      const text = readFile(t);
      if (text === null) problems.push(`${a.id} 指向的用例文件不存在：${t}`);
      else if (!inTestName(text, a.id)) problems.push(`${a.id} 指向的用例文件里没有以这个编号命名的用例：${t}`);
      else {
        a._auto = true;
        const used = INFERRED_COMMANDS.filter((c) => text.includes(c));
        if (used.length && !a.dependsOnInferred) problems.push(`${a.id} 的用例文件 ${t} 用到推断实现的命令（${used.join('、')}），AC 要标 dependsOnInferred`);
      }
    }
  }
  const paths = new Map();
  for (const p of table.paths || []) {
    if (paths.has(p.id)) problems.push(`路径编号重复：${p.id}`);
    paths.set(p.id, p);
    if (!TYPES.includes(p.type)) problems.push(`${p.id} 的类型不对：${p.type}`);
    if (!acs.has(p.ac)) problems.push(`${p.id} 指向的 AC 不存在：${p.ac}`);
  }
  const live = [...acs.values()].filter((a) => a.batch !== null);
  // 钉死的总数
  if (pinned) {
    const want = (name, got, exp) => got !== exp && problems.push(`总数不对：${name} 应为 ${exp}，现在是 ${got}`);
    want('AC', acs.size, PINNED.acs);
    want('归批的 AC', live.length, PINNED.live);
    want('作废的 AC', acs.size - live.length, PINNED.void);
    want('路径', paths.size, PINNED.paths);
    for (const [t, n] of Object.entries(PINNED.byType)) want(`${t}`, [...paths.values()].filter((p) => p.type === t).length, n);
    const mains = [...paths.values()].filter((p) => p.type === '主路径').map((p) => p.id).sort();
    if (mains.join() !== [...PINNED.mainPaths].sort().join()) problems.push(`主路径编号和钉死的 17 条不一致：${mains.join('、')}`);
    const alts = live.filter((a) => a.altPath).map((a) => a.id).sort();
    if (alts.join() !== [...PINNED.altPathAcs].sort().join()) problems.push(`替代路径和钉死的 5 条不一致：${alts.join('、') || '无'}`);
  }
  // 统计（三栏）
  const col = (a) => (!a._auto ? 'none' : a.dependsOnInferred ? 'cond' : 'auto');
  const count = (list, c) => list.filter((a) => col(a) === c).length;
  const pathAcs = [...paths.values()].map((p) => acs.get(p.ac)).filter(Boolean);
  report.push(`已自动化 ${count(pathAcs, 'auto')} / ${paths.size}（走查路径，只算无条件）；另有有条件 ${count(pathAcs, 'cond')} 条、没覆盖 ${count(pathAcs, 'none')} 条`);
  const p0 = live.filter((a) => a.priority === 'P0');
  report.push(`AC 覆盖（只算无条件）：${count(live, 'auto')} / ${live.length}（另有作废 ${acs.size - live.length} 条）；P0 ${count(p0, 'auto')} / ${p0.length}`);
  report.push(`三栏：无条件 ${count(live, 'auto')} / 有条件（依赖推断实现）${count(live, 'cond')} / 没覆盖 ${count(live, 'none')}`);
  const delivered = new Set(table.delivered || []);
  for (let b = 0; b <= 8; b++) {
    const inB = live.filter((a) => a.batch === b);
    if (!inB.length) continue;
    const miss = inB.filter((a) => a.priority === 'P0' && col(a) !== 'auto').map((a) => a.id);
    const tag = delivered.has(b) ? '已交付' : '未交付';
    report.push(`第 ${b} 批（${tag}）：无条件 ${count(inB, 'auto')} / 有条件 ${count(inB, 'cond')} / 没覆盖 ${count(inB, 'none')}（共 ${inB.length}）；P0 没有无条件用例 ${miss.length} 条` + (delivered.has(b) && miss.length ? `：${miss.join('、')}` : ''));
  }
  const inferred = live.filter((a) => a.dependsOnInferred).map((a) => a.id);
  report.push(`依赖"推断实现"的 AC（初标 ${inferred.length} 条，有用例也只算有条件）`);
  // 门禁①：主路径 + 替代路径
  const keyAcs = new Map();
  for (const p of paths.values()) if (p.type === '主路径' && acs.has(p.ac)) keyAcs.set(p.ac, p.id);
  for (const a of live) if (a.altPath && !keyAcs.has(a.id)) keyAcs.set(a.id, '替代路径');
  for (const a of live) if (a.altPath && keyAcs.get(a.id) !== '替代路径') keyAcs.set(a.id, keyAcs.get(a.id) + '（替代路径）');
  const gate1Cond = [];
  for (const [id, label] of keyAcs) {
    const a = acs.get(id);
    if (a.manual) problems.push(`主路径和替代路径不能标人工：${label} ${id}`);
    if (!delivered.has(a.batch)) continue;
    if (!a._auto) problems.push(`门禁①：第 ${a.batch} 批已交付，${label} ${id} 没有存在的自动化用例`);
    else if (a.dependsOnInferred) gate1Cond.push(id);
  }
  if (gate1Cond.length) report.push(`门禁①里依赖推断实现、只算有条件的：${gate1Cond.join('、')}`);
  // 门禁②
  for (const b of table.readyForAcceptance || []) {
    if (!delivered.has(b)) problems.push(`门禁②：第 ${b} 批要交验收，但还没标已交付（readyForAcceptance 必须在 delivered 里）`);
    const inB = live.filter((x) => x.batch === b);
    for (const a of inB) {
      const manual = typeof a.manual === 'string' && /^人工：.+/.test(a.manual);
      if (!a._auto && !manual) problems.push(`门禁②：第 ${b} 批要交验收，${a.id} 没有归属（自动化用例或"人工：原因"）`);
    }
    const cond = inB.filter((a) => col(a) === 'cond').map((a) => a.id);
    report.push(`门禁②第 ${b} 批：Q6 之前只算有条件通过 ${cond.length} 条${cond.length ? '：' + cond.join('、') : ''}`);
  }
  // 只能往前走
  if (opts.base) {
    const base = opts.base;
    for (const b of base.delivered || []) if (!delivered.has(b)) problems.push(`只能往前走：第 ${b} 批在 staging 上已标已交付，这里去掉了`);
    const ready = new Set(table.readyForAcceptance || []);
    for (const b of base.readyForAcceptance || []) if (!ready.has(b)) problems.push(`只能往前走：第 ${b} 批在 staging 上已标交验收，这里去掉了`);
    const baseDelivered = new Set(base.delivered || []);
    for (const ba of base.acs || []) {
      const a = acs.get(ba.id);
      if (baseDelivered.has(ba.batch) && a && a.batch !== ba.batch) problems.push(`只能往前走：${ba.id} 在已交付的第 ${ba.batch} 批，不能改到第 ${a.batch} 批`);
    }
  } else if (opts.base === undefined) {
    report.push('（没给 --base，没查"只能往前走"）');
  }
  return { problems, report };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const args = process.argv.slice(2);
  const bi = args.indexOf('--base');
  let base;
  if (bi >= 0) {
    const bf = args[bi + 1];
    args.splice(bi, 2);
    base = bf && existsSync(bf) && readFileSync(bf, 'utf8').trim() ? JSON.parse(readFileSync(bf, 'utf8')) : null;
    if (base === null) console.log(`基准表 ${bf} 不存在或是空的（staging 上还没有这张表），这次不查"只能往前走"`);
  }
  const file = args[0] || join(ROOT, '验收对照', '对照表.json');
  const { problems, report } = check(JSON.parse(readFileSync(file, 'utf8')), { base });
  for (const r of report) console.log(r);
  if (problems.length) {
    console.log(`\n验收对照表检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log('\n验收对照表检查通过');
}
