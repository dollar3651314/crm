#!/usr/bin/env node
// Maven 依赖没有高危漏洞（第 8 批 B8-5，07 页第 4 节第 6 条；Amos 定 A：OSV 公开漏洞库，0 元、不用账号）。
// 不叫 check-*.mjs：它要连外部的 api.osv.dev，结果随漏洞库变，不是只看仓库本身（check-*.mjs 的约定是离线、外包预检照着跑）；测试照样在 basic 跑。
// 用法：node scripts/scan-maven-osv.mjs 依赖清单…
//   依赖清单：`mvn dependency:list -DincludeScope=runtime -DoutputFile=target/deps-runtime.txt` 写出来的文件（每个模块一份），每个都要存在、至少有一条依赖。
//   本仓库自己的模块（groupId app.crm）不查。
// 判高危：OSV 给的 database_specific.severity 是 HIGH 或 CRITICAL（GitHub 公告的等级）；**没有等级的也按高危报**（宁可多报，人看过再说）。
// 失败一律红（Amos 2026-12-23"失败必须红"）：连不上、HTTP 不是 200、回包读不懂、回包条数对不上、要翻页，都退出码 1，不当"没有漏洞"。
// 只打"依赖 版本 漏洞号 等级"，不打别的。退出码：没有高危 0；有高危、出错、用法错 1。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：清单文件不存在 / 是空的 / 一条依赖都没读出来；网络错、HTTP 500、回包条数少了、回包要翻页；漏洞没有等级；同一漏洞多个依赖都报。
//   拦不了（只能靠审查）：清单不是这次构建的（CI 里同一个 job 先生成再扫）；只给了部分模块的清单；OSV 里还没收录的漏洞；
//     依赖被打进别的 jar（shade）、不走 Maven 解析的 jar；OSV 把等级标低了。
import { readFileSync, existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

export const OSV = 'https://api.osv.dev';
const OWN_GROUP = 'app.crm';

/** dependency:list 的输出 → [{name: 'g:a', version}]（去重、去掉本仓库模块）；读不出任何一条抛错。 */
export function parseDeps(text, file = '依赖清单') {
  const out = new Map();
  for (const line of text.split('\n')) {
    const tok = line.trim().split(/\s+/)[0] || '';
    const p = tok.split(':');
    if (p.length !== 5 && p.length !== 6) continue;
    const [g, a] = p, version = p[p.length - 2], scope = p[p.length - 1];
    if (!/^(compile|runtime|provided|system|test)$/.test(scope) || !g || !a || !version) continue;
    if (g === OWN_GROUP) continue;
    out.set(`${g}:${a}@${version}`, { name: `${g}:${a}`, version });
  }
  if (!out.size && !/^\s*none\s*$/m.test(text)) throw new Error(`${file}：一条依赖都没读出来（不是 mvn dependency:list 的输出？）`);
  return [...out.values()];
}

async function post(fetchFn, path, body) {
  const r = await fetchFn(OSV + path, { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) });
  if (r.status !== 200) throw new Error(`OSV ${path} 回 HTTP ${r.status}`);
  return r.json();
}
async function get(fetchFn, path) {
  const r = await fetchFn(OSV + path);
  if (r.status !== 200) throw new Error(`OSV ${path} 回 HTTP ${r.status}`);
  return r.json();
}

/** 一条漏洞的等级：HIGH / CRITICAL / MODERATE / LOW；没有 → '没有等级'。 */
export function severityOf(vuln) {
  const s = String(vuln?.database_specific?.severity || '').toUpperCase();
  return s || '没有等级';
}
export const isHigh = (sev) => sev === 'HIGH' || sev === 'CRITICAL' || sev === '没有等级';

/** 查一批依赖：返回 [{dep, id, severity}]（只返回高危）。fetchFn 默认全局 fetch（测试换掉）。 */
export async function scan(deps, fetchFn = fetch) {
  const hits = [];
  const detail = new Map();
  for (let i = 0; i < deps.length; i += 500) {
    const batch = deps.slice(i, i + 500);
    const res = await post(fetchFn, '/v1/querybatch', { queries: batch.map((d) => ({ package: { name: d.name, ecosystem: 'Maven' }, version: d.version })) });
    if (!Array.isArray(res?.results) || res.results.length !== batch.length) throw new Error(`OSV 回包条数不对：问了 ${batch.length} 条，回了 ${res?.results?.length ?? '读不懂的东西'}`);
    for (const [k, r] of res.results.entries()) {
      if (r?.next_page_token) throw new Error(`${batch[k].name} ${batch[k].version} 的漏洞要翻页（太多），人看一下`);
      for (const v of r?.vulns || []) {
        if (!v?.id) throw new Error(`OSV 回包里有没有编号的漏洞（${batch[k].name}）`);
        if (!detail.has(v.id)) detail.set(v.id, severityOf(await get(fetchFn, `/v1/vulns/${encodeURIComponent(v.id)}`)));
        const sev = detail.get(v.id);
        if (isHigh(sev)) hits.push({ dep: batch[k], id: v.id, severity: sev });
      }
    }
  }
  return hits;
}

export async function run(files, fetchFn = fetch) {
  if (!files.length) throw new Error('没给依赖清单（mvn dependency:list -DoutputFile=… 写出来的文件）');
  const deps = new Map();
  for (const f of files) {
    if (!existsSync(f)) throw new Error(`${f}：依赖清单不存在`);
    const text = readFileSync(f, 'utf8');
    if (!text.trim()) throw new Error(`${f}：依赖清单是空的`);
    for (const d of parseDeps(text, f)) deps.set(`${d.name}@${d.version}`, d);
  }
  if (!deps.size) throw new Error('所有清单里都没有依赖');
  return { count: deps.size, hits: await scan([...deps.values()], fetchFn) };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    const { count, hits } = await run(process.argv.slice(2));
    if (hits.length) {
      for (const h of hits) console.log(`✗ ${h.dep.name} ${h.dep.version}：${h.id}（${h.severity}）`);
      console.log(`Maven 依赖有 ${hits.length} 条高危漏洞（共查 ${count} 个依赖，OSV）`);
      process.exitCode = 1;
    } else console.log(`Maven 依赖没有高危漏洞（共查 ${count} 个依赖，OSV）`);
  } catch (e) {
    console.log(`✗ ${e.message}`);
    process.exitCode = 1;
  }
}
