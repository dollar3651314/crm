#!/usr/bin/env node
// 验收对照表检查（技术方案 12.2，说明书 39 章 AC-39-02）。不依赖任何库。CI basic 跑。
// 用法：node scripts/check-coverage.mjs [对照表路径]（默认 验收对照/对照表.json）
// 做什么：
//   ① 格式：AC 编号唯一、格式 AC-NN-xx；batch 是 0～8 或 null（null 必须写 void 原因）；路径编号唯一、类型是 主路径 / 分支 / 出错、指向存在的 AC。
//   ② 用例存在：tests 里的每个文件都存在，而且文件里出现这个 AC 编号（不然不算"存在的自动化用例号"）。
//   ③ 统计：打印"已自动化 x / 145"（路径）、AC 覆盖（总数、P0、各批），P0 没覆盖的按批次列出；依赖"推断实现"接口的单列。
//   ④ 门禁①：delivered 里的批次，主路径对应的 AC 都要有存在的自动化用例，少一条就失败。
//   ⑤ 门禁②：readyForAcceptance 里的批次，每条 AC 都要有归属（自动化用例或"人工：原因"），少一条就失败。
// 退出码：有问题 1，没有 0。
import { existsSync, readFileSync } from 'node:fs';
import { join, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const TYPES = ['主路径', '分支', '出错'];

/** 检查一份对照表；readFile(path) 返回文件内容或 null（测试可以替换）。返回 { problems, report } */
export function check(table, readFile = (p) => (existsSync(join(ROOT, p)) ? readFileSync(join(ROOT, p), 'utf8') : null)) {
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
      const text = readFile(t);
      if (text === null) problems.push(`${a.id} 指向的用例文件不存在：${t}`);
      else if (!text.includes(a.id)) problems.push(`${a.id} 指向的用例文件里没有这个编号：${t}`);
      else a._auto = true;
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
  const autoPaths = [...paths.values()].filter((p) => acs.get(p.ac)?._auto).length;
  report.push(`已自动化 ${autoPaths} / ${paths.size}（走查路径）`);
  const p0 = live.filter((a) => a.priority === 'P0');
  report.push(`AC 覆盖：${live.filter((a) => a._auto).length} / ${live.length}（另有作废 ${acs.size - live.length} 条）；P0 ${p0.filter((a) => a._auto).length} / ${p0.length}`);
  const delivered = new Set(table.delivered || []);
  for (let b = 0; b <= 8; b++) {
    const inB = live.filter((a) => a.batch === b);
    if (!inB.length) continue;
    const miss = inB.filter((a) => a.priority === 'P0' && !a._auto).map((a) => a.id);
    const tag = delivered.has(b) ? '已交付' : '未交付';
    report.push(`第 ${b} 批（${tag}）：自动化 ${inB.filter((a) => a._auto).length} / ${inB.length}；P0 未覆盖 ${miss.length} 条` + (delivered.has(b) && miss.length ? `：${miss.join('、')}` : ''));
  }
  const inferred = live.filter((a) => a.dependsOnInferred).map((a) => a.id);
  report.push(`依赖"推断实现"接口的 AC（单列，不算验收通过）：${inferred.length} 条${inferred.length ? "：" + inferred.join("、") : ""}`);
  // 门禁①
  for (const p of paths.values()) {
    const a = acs.get(p.ac);
    if (p.type === '主路径' && a && delivered.has(a.batch) && !a._auto) problems.push(`门禁①：第 ${a.batch} 批已交付，主路径 ${p.id}（${p.ac}）没有存在的自动化用例`);
  }
  // 门禁②
  for (const b of table.readyForAcceptance || []) {
    for (const a of live.filter((x) => x.batch === b)) {
      const manual = typeof a.manual === 'string' && /^人工：.+/.test(a.manual);
      if (!a._auto && !manual) problems.push(`门禁②：第 ${b} 批要交验收，${a.id} 没有归属（自动化用例或"人工：原因"）`);
    }
  }
  return { problems, report };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const file = process.argv[2] || join(ROOT, '验收对照', '对照表.json');
  const { problems, report } = check(JSON.parse(readFileSync(file, 'utf8')));
  for (const r of report) console.log(r);
  if (problems.length) {
    console.log(`\n验收对照表检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log('\n验收对照表检查通过');
}
