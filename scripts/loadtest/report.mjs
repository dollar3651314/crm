// 压测结果报告（第 8 批 B8-4）：k6 的汇总（handleSummary 写的 summary.json）+ 机器规格、限制、数据量 → 一页 Markdown。
// 格式固定（用例核对）：标题、结论、"小规模，不代表正式结果"（scale < 1 或 --smoke 时）、机器、限制（容器里看到的 nproc / cgroup，研发案例《限 CPU 压测没限住容器里的测试》）、
// 已知限制（紧跟结论：几个 k6 容器、各几个并发、同一地址最多几个连接；#174 复审 🟡1 🟡4）、
// 数据量、参数、总的 P95 和错误率、每个接口一行（按 P95 从慢到快）、超过 2 秒的接口。
export const P95_LIMIT_MS = 2000;
export const ERR_LIMIT = 0.01;

const num = (x, d = 0) => (x === undefined || x === null || Number.isNaN(x) ? '—' : Number(x).toFixed(d));

/** summary.json → { total: {p95, count, failRate}, eps: [{id, p95, med, max, count, failRate}] } */
export function parseSummary(s) {
  const m = s.metrics ?? {};
  const dur = (k) => m[k]?.values ?? m[k] ?? {};
  const eps = [];
  for (const k of Object.keys(m)) {
    const mm = /^http_req_duration\{ep:(.+)\}$/.exec(k);
    if (!mm) continue;
    const v = dur(k);
    const f = dur(`http_req_failed{ep:${mm[1]}}`);
    eps.push({ id: mm[1], p95: v['p(95)'], med: v.med, max: v.max, count: v.count, failRate: f.rate ?? 0 });
  }
  eps.sort((a, b) => (b.p95 ?? 0) - (a.p95 ?? 0));
  const t = dur('http_req_duration');
  return { total: { p95: t['p(95)'], med: t.med, max: t.max, count: t.count, failRate: dur('http_req_failed').rate ?? 0 }, eps };
}

/**
 * 几个 k6 容器（分片）的汇总合成一份（同 summary.json 的形状）：请求数、错误次数相加（错误率按次数算，准确）；
 * P95、中位、最大取各分片里最大的（偏保守：合起来的 P95 不会超过各分片 P95 的最大值，这个值 < 2 秒，真实的也 < 2 秒）
 */
export function mergeSummaries(list) {
  if (list.length === 1) return list[0];
  const metrics = {};
  const keys = new Set(list.flatMap((s) => Object.keys(s.metrics ?? {})));
  for (const k of keys) {
    const vs = list.map((s) => s.metrics?.[k]?.values ?? s.metrics?.[k]).filter(Boolean);
    if (/^http_req_duration(\{|$)/.test(k)) {
      const count = vs.reduce((a, v) => a + (v.count ?? 0), 0);
      const mx = (f) => Math.max(...vs.map((v) => v[f] ?? -Infinity));
      metrics[k] = { values: { count, avg: count ? vs.reduce((a, v) => a + (v.avg ?? 0) * (v.count ?? 0), 0) / count : undefined, med: mx('med'), 'p(95)': mx('p(95)'), max: mx('max') } };
    } else if (/^http_req_failed(\{|$)/.test(k)) {
      const passes = vs.reduce((a, v) => a + (v.passes ?? 0), 0);
      const fails = vs.reduce((a, v) => a + (v.fails ?? 0), 0);
      metrics[k] = { values: { passes, fails, rate: passes + fails ? passes / (passes + fails) : 0 } };
    }
  }
  return { metrics };
}

/** 是否达标（AC-35-08）：总 P95 < 2 秒、错误率 < 1%；返回 { pass, why[] } */
export function verdict(r) {
  const why = [];
  if (!(r.total.p95 < P95_LIMIT_MS)) why.push(`总 P95 ${num(r.total.p95)} ms ≥ ${P95_LIMIT_MS} ms`);
  if (!(r.total.failRate < ERR_LIMIT)) why.push(`错误率 ${num(r.total.failRate * 100, 2)}% ≥ ${ERR_LIMIT * 100}%`);
  if (!r.total.count) why.push('一个请求都没有');
  return { pass: why.length === 0, why };
}

/** info：{ when, scale, smoke, params, host, limits: {service: {nproc, cpuMax, memMax}}, rows: {table: n}, vus, duration, base } */
export function render(summary, info) {
  const r = parseSummary(summary);
  const v = verdict(r);
  const small = info.smoke || !(info.scale >= 1);
  const L = [];
  L.push(`# 压测报告（AC-35-08）${small ? '——小规模，不代表正式结果' : ''}`, '');
  L.push(`- 时间：${info.when}`);
  L.push(`- 结论：${v.pass ? '达标' : '不达标'}（总 P95 ${num(r.total.p95)} ms，要 < ${P95_LIMIT_MS} ms；错误率 ${num(r.total.failRate * 100, 2)}%，要 < ${ERR_LIMIT * 100}%）${v.pass ? '' : `：${v.why.join('；')}`}`);
  const split = info.split ?? [info.vus];
  L.push(`- 已知限制：并发分 ${split.length} 个 k6 容器跑（各 ${split.join(' / ')} 个并发），每个容器一个地址 = 假设真实用户来自不同地址；web 同一地址最多 ${info.perIp ?? '—'} 个连接，超出 503（BUSY）——真实用户若多人共用一个出口地址（同一办公室、同一运营商 NAT），超过 ${info.perIp ?? '—'} 个同时请求会被 503，这份报告没覆盖`);
  if (small) L.push('- **小规模，不代表正式结果**：只证明造数、压测、出报告这条路走得通。正式压测按 AC-35-08 在生产规格的机器上（4 vCPU / 16 GB，N5 / Q3）、scale = 1 预造 12 个月数据再跑');
  L.push('', '## 机器和限制', '');
  L.push(`- 宿主机：${info.host.cpus} 核、内存 ${info.host.memGb} GB、${info.host.os}`);
  L.push('- 限制是否真作用在被测进程上（在容器里看，研发案例《限 CPU 压测没限住容器里的测试》）：', '');
  L.push('| 容器 | nproc | CPU 上限（cgroup 配额 周期；max = 不限） | 内存上限（cgroup，字节） |', '|---|---|---|---|');
  for (const [svc, x] of Object.entries(info.limits)) L.push(`| ${svc} | ${x.nproc} | ${x.cpuMax} | ${x.memMax} |`);
  L.push('', '## 数据量和参数', '');
  L.push(`- 造数参数：${info.params}`);
  L.push(`- 库里行数：${Object.entries(info.rows).map(([k, n]) => `${k} ${n}`).join('、')}`);
  L.push(`- 压测：${info.vus} 个并发、${info.duration}、目标 ${info.base}；请求总数 ${num(r.total.count)}`);
  if (split.length > 1) L.push('- 多个 k6 容器的结果：请求数、错误率按次数合并，P95、中位、最大取各容器里最大的（偏保守）');
  L.push('', '## 每个接口（按 P95 从慢到快）', '');
  L.push('| 接口 | 请求数 | 中位 ms | P95 ms | 最大 ms | 错误率 | 2 秒内 |', '|---|---|---|---|---|---|---|');
  for (const e of r.eps) L.push(`| ${e.id} | ${num(e.count)} | ${num(e.med)} | ${num(e.p95)} | ${num(e.max)} | ${num(e.failRate * 100, 2)}% | ${e.p95 < P95_LIMIT_MS && e.failRate < ERR_LIMIT ? '是' : '**否**'} |`);
  const slow = r.eps.filter((e) => !(e.p95 < P95_LIMIT_MS) || !(e.failRate < ERR_LIMIT));
  L.push('', '## 慢的 / 出错的接口', '');
  L.push(slow.length ? slow.map((e) => `- ${e.id}：P95 ${num(e.p95)} ms、错误率 ${num(e.failRate * 100, 2)}%`).join('\n') : '- 没有');
  L.push('');
  return { markdown: L.join('\n'), verdict: v, result: r };
}
