#!/usr/bin/env node
// web 的 Nginx 配置里"不许悄悄去掉"的几条（PR #29 第 2 轮 🟡1：e2e 单独抓不住——去掉 proxy_request_buffering off 后
// cgroup v1 上 e2e 永远绿、v2 上偶发红；所以改成读配置的机器检查，CI basic 跑）。读 web/nginx.conf（location）和 web/http.conf（区、map）。
//
// 查的东西：
//   证件上传 location = /api/portal/kyc：要有 auth_request（指向一个 internal、不带请求体、不判请求体大小（client_max_body_size 0）、
//     转给 /api/portal/auth/session 的 location），
//     要用 try_files 跳到一个命名 location；自己不许有 limit_conn（limit_conn 在登录检查之前算数，没登录的也会占名额）。
//   那个命名 location：proxy_request_buffering off、proxy_http_version 1.1、client_body_timeout（≤ 15s）、两个 limit_conn
//     （一个按 $binary_remote_addr 的区、一个按"全站一个计数"的区：键是 map 出来的常量）、limit_conn_status 503、error_page 503 跳到回 BUSY 的 location。
//   location /api/：client_max_body_size ≤ 64k、client_body_buffer_size ≥ client_max_body_size（整个请求体放内存、不写临时文件）、
//     client_body_timeout（≤ 15s）、同样两个 limit_conn + 503；不许关缓冲（关了慢请求会占住 Tomcat 线程，评估见 nginx.conf）。
//   追踪号：每个 proxy_pass 的 location 都 proxy_set_header X-Trace-Id $request_id；回 BUSY 的 location 响应体里带 "traceId":"$request_id"（🟢3）。
//   /api 下面不许再有别的 location（前缀、^~ 都算），整个文件不许有正则 location：新加的会绕开上面的上限，要加先改这个检查。上面几个 location 里不许有 if、include（看不见里面）。
//
// 怎么读：按 Nginx 的语法手写的分词（# 注释、单双引号、反斜杠转义、; { }），不用正则；注释里、引号里的字不会被当成指令。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：指令写在注释里、写成 on、挪到别的 location、只留一个 limit_conn、两个 limit_conn 用同一个区、
//     全站区的键换成可能为空的变量、limit_conn 挪回精确 location、/api/ 上限调大或缓冲调小、/api/ 关缓冲、去掉 auth_request、
//     auth_request 指向的 location 不是 internal、带请求体或沿用外面的 1 MB 上限、另写一个正则 location（~ ^/a.i/ 这种看不出是 /api 的也拦）或 ^~ /api/portal/ 绕开、location 里套 if / include、
//     BUSY 不带 traceId、某个 proxy_pass 不传 X-Trace-Id。
//   拦不了（靠审查和 e2e）：server 块（web/tls.sh 生成）里覆盖这些设置；Dockerfile 不拷这两个文件或拷错位置；
//     数值本身合不合理（只查上限，不查 2 和 4 这类数选得对不对）；crm-app 那边 /api/portal/auth/session 的实现对不对（PortalHttpTest 测）。
// 用法：node scripts/check-nginx.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

/** 分词：返回 [{ t: 'word' | ';' | '{' | '}', v, line }]；# 到行尾是注释（引号里的 # 不算） */
export function tokens(text) {
  const out = [];
  let i = 0;
  let line = 1;
  const space = (c) => c === ' ' || c === '\t' || c === '\r' || c === '\n';
  while (i < text.length) {
    const c = text[i];
    if (c === '\n') line++;
    if (space(c)) { i++; continue; }
    if (c === '#') { while (i < text.length && text[i] !== '\n') i++; continue; }
    if (c === ';' || c === '{' || c === '}') { out.push({ t: c, v: c, line }); i++; continue; }
    let v = '';
    const at = line;
    while (i < text.length) {
      const d = text[i];
      if (d === '"' || d === "'") {
        i++;
        while (i < text.length && text[i] !== d) {
          if (text[i] === '\\' && i + 1 < text.length) i++;
          if (text[i] === '\n') line++;
          v += text[i++];
        }
        if (i >= text.length) throw new Error(`第 ${at} 行的引号没有配对`);
        i++;
        continue;
      }
      if (space(d) || d === ';' || d === '{' || d === '}') break;
      if (d === '\\' && i + 1 < text.length) i++;
      v += text[i++];
    }
    out.push({ t: 'word', v, line: at });
  }
  return out;
}

/** 解析成指令树：[{ name, args, line, children? }] */
export function parse(text) {
  const tk = tokens(text);
  let p = 0;
  function block(top) {
    const list = [];
    while (p < tk.length) {
      if (tk[p].t === '}') {
        if (top) throw new Error(`第 ${tk[p].line} 行多了一个 }`);
        p++;
        return list;
      }
      if (tk[p].t !== 'word') throw new Error(`第 ${tk[p].line} 行：${tk[p].v} 前面没有指令名`);
      const d = { name: tk[p].v, args: [], line: tk[p].line };
      p++;
      while (p < tk.length && tk[p].t === 'word') d.args.push(tk[p++].v);
      if (p >= tk.length) throw new Error(`第 ${d.line} 行的 ${d.name} 没有以 ; 或 { 结束`);
      if (tk[p].t === '{') { p++; d.children = block(false); } else if (tk[p].t === ';') p++;
      else throw new Error(`第 ${d.line} 行的 ${d.name} 后面多了 }`);
      list.push(d);
    }
    if (!top) throw new Error('少了一个 }');
    return list;
  }
  return block(true);
}

/** "64k"、"1m"、"1024" → 字节；认不出返回 NaN */
export function size(s) {
  if (typeof s !== 'string' || s === '') return NaN;
  const last = s[s.length - 1].toLowerCase();
  const mul = last === 'k' ? 1024 : last === 'm' ? 1024 * 1024 : last === 'g' ? 1024 * 1024 * 1024 : 1;
  const num = mul === 1 ? s : s.slice(0, -1);
  for (const ch of num) if (ch < '0' || ch > '9') return NaN;
  return num === '' ? NaN : Number(num) * mul;
}
/** "15s"、"15"、"1m" → 秒；认不出返回 NaN */
export function seconds(s) {
  if (typeof s !== 'string' || s === '') return NaN;
  const last = s[s.length - 1].toLowerCase();
  const mul = last === 's' ? 1 : last === 'm' ? 60 : last === 'h' ? 3600 : 0;
  const num = mul === 0 ? s : s.slice(0, -1);
  for (const ch of num) if (ch < '0' || ch > '9') return NaN;
  return num === '' ? NaN : Number(num) * (mul || 1);
}

const API_BODY_MAX = 64 * 1024;
const TIMEOUT_MAX = 15;

/** 查 nginx.conf（站点）+ http.conf（区），返回问题清单 */
export function checkNginx(siteText, httpText) {
  const problems = [];
  let site;
  let http;
  try { site = parse(siteText); } catch (e) { return [`web/nginx.conf 解析不了：${e.message}`]; }
  try { http = parse(httpText); } catch (e) { return [`web/http.conf 解析不了：${e.message}`]; }
  const locations = site.filter((d) => d.name === 'location');
  const key = (d) => d.args.join(' ');
  const loc = (k) => locations.find((d) => key(d) === k);
  const all = (d, name) => (d.children ?? []).filter((x) => x.name === name);
  const one = (d, name) => all(d, name)[0];
  const arg = (d, name) => one(d, name)?.args[0];

  // 区：名字 → 键；map：变量 → [{ from, to }]
  const zones = new Map();
  for (const d of http.filter((x) => x.name === 'limit_conn_zone')) {
    const z = d.args.find((a) => a.startsWith('zone='));
    if (z) zones.set(z.slice(5).split(':')[0], d.args[0]);
  }
  const maps = new Map();
  for (const d of http.filter((x) => x.name === 'map')) maps.set(d.args[1], (d.children ?? []).map((x) => ({ from: x.name, to: x.args[0] })));
  const isConstant = (v) => {
    const m = maps.get(v);
    return !!m && m.length === 1 && m[0].from === 'default' && typeof m[0].to === 'string' && m[0].to !== '' && !m[0].to.includes('$');
  };

  const noHidden = (d, where) => {
    for (const x of d.children ?? []) if (x.name === 'if' || x.name === 'include') problems.push(`${where} 里有 ${x.name}（第 ${x.line} 行）：里面的设置这里看不见，不许用`);
  };
  /** 两个 limit_conn：一个按客户端地址、一个全站一个计数；超了 503 跳到回 BUSY 的 location */
  const limits = (d, where) => {
    const lc = all(d, 'limit_conn');
    if (lc.length !== 2) { problems.push(`${where} 要正好两个 limit_conn（按 IP 一个、全站一个），现在 ${lc.length} 个`); return; }
    const keys = lc.map((x) => zones.get(x.args[0]));
    if (lc[0].args[0] === lc[1].args[0]) problems.push(`${where} 的两个 limit_conn 用了同一个区 ${lc[0].args[0]}`);
    if (keys.some((k) => k === undefined)) problems.push(`${where} 的 limit_conn 用了 web/http.conf 里没有的区`);
    if (!keys.includes('$binary_remote_addr')) problems.push(`${where} 没有按客户端地址（$binary_remote_addr）的 limit_conn`);
    if (!keys.some((k) => k !== undefined && isConstant(k))) problems.push(`${where} 没有全站一个计数的 limit_conn（区的键要是 map 出来、只有 default 一个非空常量的变量；键为空的请求 Nginx 不计数）`);
    for (const x of lc) if (!(Number(x.args[1]) > 0)) problems.push(`${where} 的 limit_conn ${x.args[0]} 数不对`);
    if (arg(d, 'limit_conn_status') !== '503') problems.push(`${where} 要 limit_conn_status 503`);
    const ep = all(d, 'error_page').find((x) => x.args[0] === '503');
    if (!ep || ep.args[1] !== '=' || !ep.args[2]?.startsWith('@')) problems.push(`${where} 要 error_page 503 = @…（回 JSON 的 BUSY）`);
    else busyTargets.add(ep.args[2]);
  };
  const timeout = (d, where) => {
    const t = seconds(arg(d, 'client_body_timeout'));
    if (!(t <= TIMEOUT_MAX)) problems.push(`${where} 要 client_body_timeout 而且不超过 ${TIMEOUT_MAX}s`);
  };
  const busyTargets = new Set();

  // /api 下面只许这几个 location
  const KNOWN = new Set(['/api/', '= /api/portal/kyc']);
  for (const d of locations) {
    const k = key(d);
    if (d.args[0] === '~' || d.args[0] === '~*') {
      problems.push(`location ${k}（第 ${d.line} 行）是正则 location：正则比前缀先匹配，可能盖住 /api 的设置，不许用`);
      continue;
    }
    if (KNOWN.has(k)) continue;
    const path = d.args[d.args.length - 1] ?? '';
    if (path.includes('/api') || path.includes('api/')) problems.push(`location ${k}（第 ${d.line} 行）落在 /api 下面：会绕开 /api/ 和证件上传的上限；要加先改 scripts/check-nginx.mjs`);
  }

  // /api/
  const api = loc('/api/');
  if (!api) problems.push('没有 location /api/');
  else {
    noHidden(api, 'location /api/');
    const max = size(arg(api, 'client_max_body_size'));
    const buf = size(arg(api, 'client_body_buffer_size'));
    if (!(max <= API_BODY_MAX)) problems.push(`location /api/ 的 client_max_body_size 要写、而且不超过 64k（现在 ${arg(api, 'client_max_body_size') ?? '没写'}）`);
    if (!(buf >= max)) problems.push(`location /api/ 的 client_body_buffer_size 要不小于 client_max_body_size（整个请求体放内存、不写临时文件），现在 ${arg(api, 'client_body_buffer_size') ?? '没写'}`);
    if (arg(api, 'proxy_request_buffering') === 'off') problems.push('location /api/ 不许关缓冲（proxy_request_buffering off）：慢请求会一直占着 Tomcat 线程');
    timeout(api, 'location /api/');
    limits(api, 'location /api/');
  }

  // 证件上传
  const kyc = loc('= /api/portal/kyc');
  if (!kyc) problems.push('没有 location = /api/portal/kyc');
  else {
    noHidden(kyc, 'location = /api/portal/kyc');
    if (all(kyc, 'limit_conn').length) problems.push('location = /api/portal/kyc 自己不许有 limit_conn（在登录检查之前算数，没登录的也占名额）：写在 try_files 跳到的命名 location 里');
    const ar = arg(kyc, 'auth_request');
    if (!ar || ar === 'off') problems.push('location = /api/portal/kyc 要 auth_request（读请求体之前先查登录）');
    else {
      const a = loc(`= ${ar}`);
      if (!a) problems.push(`auth_request 指向的 ${ar} 没有对应的 location = ${ar}`);
      else {
        if (!one(a, 'internal')) problems.push(`location = ${ar} 要 internal（外面访问不到）`);
        if (arg(a, 'proxy_pass_request_body') !== 'off') problems.push(`location = ${ar} 要 proxy_pass_request_body off（查登录不带请求体）`);
        if (arg(a, 'client_max_body_size') !== '0') problems.push(`location = ${ar} 要 client_max_body_size 0（子请求也按主请求的长度判上限，不写就按外面的 1 MB，大上传在这里 413、登录检查当出错回 500）`);
        if (!(arg(a, 'proxy_pass') ?? '').endsWith('/api/portal/auth/session')) problems.push(`location = ${ar} 要转给 crm-app 的 /api/portal/auth/session`);
      }
    }
    const tf = one(kyc, 'try_files');
    const target = tf?.args[tf.args.length - 1];
    if (!target?.startsWith('@')) problems.push('location = /api/portal/kyc 要用 try_files 跳到一个命名 location（连接数上限写在那里）');
    else {
      const up = loc(target);
      if (!up) problems.push(`try_files 跳到的 ${target} 没有对应的 location`);
      else {
        const w = `location ${target}`;
        noHidden(up, w);
        if (arg(up, 'proxy_request_buffering') !== 'off') problems.push(`${w} 要 proxy_request_buffering off（先缓冲时 30 MB 写进临时目录、算在 web 的 16 MB 里，被 OOM 杀）`);
        if (arg(up, 'proxy_http_version') !== '1.1') problems.push(`${w} 要 proxy_http_version 1.1（不缓冲时转分块上传要 1.1；1.0 下 413 会卡 60 秒）`);
        if (!one(up, 'proxy_pass')) problems.push(`${w} 要 proxy_pass`);
        if (!(size(arg(up, 'client_max_body_size')) > 0)) problems.push(`${w} 要写 client_max_body_size（分块上传在这里边收边判）`);
        timeout(up, w);
        limits(up, w);
      }
    }
  }

  // 追踪号
  for (const d of locations) {
    if (!one(d, 'proxy_pass')) continue;
    const ok = all(d, 'proxy_set_header').some((x) => x.args[0].toLowerCase() === 'x-trace-id' && x.args[1] === '$request_id');
    if (!ok) problems.push(`location ${key(d)}（第 ${d.line} 行）转给 crm-app 时要 proxy_set_header X-Trace-Id $request_id（和 BUSY 回的 traceId 同一个值）`);
  }
  for (const t of busyTargets) {
    const b = loc(t);
    const ret = b && one(b, 'return');
    if (!ret || ret.args[0] !== '503' || !(ret.args[1] ?? '').includes('"traceId":"$request_id"') || !(ret.args[1] ?? '').includes('"code":"BUSY"')) {
      problems.push(`${t} 要 return 503 带 "code":"BUSY" 和 "traceId":"$request_id" 的 JSON`);
    }
  }
  return [...new Set(problems)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const problems = checkNginx(readFileSync(join(root, 'web/nginx.conf'), 'utf8'), readFileSync(join(root, 'web/http.conf'), 'utf8'));
  if (problems.length) {
    console.error(`web 的 Nginx 配置有 ${problems.length} 处问题：`);
    for (const p of problems) console.error(`  - ${p}`);
    process.exit(1);
  }
  console.log('web 的 Nginx 配置：证件上传不缓冲 + 先查登录 + 两个连接数上限、/api/ 64 KB 上限 + 两个连接数上限、追踪号，都在');
}
