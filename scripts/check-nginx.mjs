#!/usr/bin/env node
// web 的 Nginx 配置里"不许悄悄去掉"的几条（PR #29 第 2 轮 🟡1：e2e 单独抓不住——去掉 proxy_request_buffering off 后
// cgroup v1 上 e2e 永远绿、v2 上偶发红；所以改成读配置的机器检查，CI basic 跑）。读 web/nginx.conf（location）、web/http.conf（区、map、请求头）
// 和 web/Dockerfile（worker_connections）。第 3 轮按"/api/ 分三类"改写（理由在 nginx.conf 开头）。
//
// 查的东西：
//   免登录的 location /api/、/api/admin/auth/、/api/portal/auth/（写成 ^~ 也认）：client_max_body_size ≤ 4k、client_body_buffer_size ≥ 上限、
//     client_body_timeout 5s～10s、只有一个按 $binary_remote_addr 的 limit_conn（**不许有全站区**：没登录的人会拿它锁死别人）、503 跳 BUSY、要 proxy_pass。
//   要登录的 location /api/admin/、/api/portal/：auth_request 指向对的会话查询 location；自己不许有 limit_conn；try_files 跳到命名 location，
//     那里 client_max_body_size ≤ 64k、缓冲 ≥ 上限、读超时 ≤ 15s、两个 limit_conn（按 IP 一个；全站一个，键是 $crm_has_body，后台和门户不同区）、503 跳 BUSY；
//     error_page 401 = @…，那个 location 回 401 JSON、带 traceId。
//   会话查询 location：internal、proxy_pass_request_body off、client_max_body_size 0、转给对应的 /api/admin|portal/auth/session；
//     里面只许有一个 if，而且只能是 if ($crm_has_body = "") { return 204; }（不带请求体的直接放行）。
//   $crm_has_body：http.conf 里 map "$server_protocol:$http_content_length:$http_transfer_encoding" $crm_has_body，只有 "~^HTTP/1\.[01]:0*:$" → ""
//     和 default → 非空常量两条。**前提是 HTTP/2（第 4 轮 🔴1）**：HTTP/2、HTTP/3 的请求体可以不带 Content-Length，也没有 Transfer-Encoding，
//     只看这两个头会把它们当成"不带请求体"（放行会话查询、不计数）；所以只有 HTTP/1.x 能判成"不带"，别的协议一律算"带"。
//     web/tls.sh 生成的 server 块开了 http2 / http3 / quic 时，map 的源不是以 $server_protocol 开头就报（map 本身也一律要求上面这个写法）。
//   web/tls.sh（server 块）：不许写 proxy_request_buffering、client_body_in_file_only、satisfy、client_max_body_size、client_body_buffer_size、
//     client_header_timeout、large_client_header_buffers、limit_conn、limit_req、auth_request（会盖掉或绕开 location 里的设置）。
//   证件上传 = /api/portal/kyc：auth_request 同上（门户）、limit_req（区按 $binary_remote_addr）、自己不许有 limit_conn；try_files 跳去的命名 location：
//     proxy_request_buffering off、proxy_http_version 1.1、client_max_body_size、读超时 5s～15s、proxy_send_timeout / proxy_read_timeout ≥ 60s、两个 limit_conn（按 IP 的键只给带请求体的：
//     map $crm_has_body → "" / $binary_remote_addr；全站的键 $crm_has_body）、503 跳 BUSY。
//   全文件（nginx.conf 和 http.conf 都查，第 4 轮 🔴1：以前只查 nginx.conf，http.conf 里写 proxy_request_buffering off 照样放行）：
//     proxy_request_buffering off 只许出现在证件上传那个命名 location；不许 client_body_in_file_only、satisfy；两个文件顶层都不许 include；
//     /api 下面只许上面这几个 location（前缀、^~、= 都算），不许正则 location；查的这些 location 里不许 include，除会话查询那一种 if 外不许 if。
//   请求头（http.conf）：client_header_timeout ≤ 10s；large_client_header_buffers 块数 × 块大小 ≤ 8k。
//   Dockerfile：有一行 RUN sed 把 worker_connections 改成 ≤ 64 的数（并 grep 核对；第 4 轮：HTTPS 下 2 × 128 个半请求头连接就把工作进程挤爆）。
//   追踪号：每个 proxy_pass 的 location 都 proxy_set_header X-Trace-Id $request_id；BUSY、401 的 JSON 带 "traceId":"$request_id"。
//
// 怎么读：按 Nginx 的语法手写的分词（# 注释、单双引号、反斜杠转义、; { }），不用正则；注释里、引号里的字不会被当成指令。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：指令写在注释里、写成 on、挪到别的 location、少一个或多一个 limit_conn、两个 limit_conn 用同一个区、全站区的键换成别的变量、
//     $crm_has_body 的 map 改了源或多了分支、limit_conn 挪回外面的 location、免登录的加回全站区、去掉 auth_request、会话查询 location 不是 internal、
//     带请求体、沿用 1 MB、转错地址、if 改成别的条件、上限调大或缓冲调小、关缓冲（含别的 location 里关）、client_body_in_file_only、satisfy、顶层 include、
//     另写正则 location 或 ^~ /api/portal/ 之类绕开、location 里套 if / include、BUSY / 401 不带 traceId、某个 proxy_pass 不传 X-Trace-Id、
//     请求头超时和缓冲调大、worker_connections 调大或删掉；$crm_has_body 不看协议（tls.sh 开着 http2 时另报一条）、http.conf 里关缓冲 / 写临时文件 / satisfy / include、
//     tls.sh 的 server 块里写上限、关缓冲、limit_conn 之类。
//   拦不了（靠审查和 e2e）：web/tls.sh 只按上面列的指令名逐行找（它是 shell 脚本，不按 Nginx 语法解析），换个写法看不见——例如变量拼出指令名，或用 printf 拼接时指令名前面紧挨着 \n（`printf '...;\nlimit_conn ...'`，这一行里 limit_conn 前面是 n 不是空白，正则就查不到）；
//     镜像自带的 nginx.conf 里覆盖这些设置；HTTP/2 下"没登录 401"由 scripts/web-tls-check.sh ⑥ 用真 Nginx 核（CI e2e job 跑）；
//     **路径分类**：Nginx 按解码、合并斜杠后的路径挑 location，带分号的路径（/api/admin;x/staff）在 Nginx 眼里不是 /api/admin/ 前缀、落进免登录的 /api/，
//     而 Spring 去掉分号参数后可能路由到后台接口——Nginx 的分类和后端路由不保证一致，这里的上限、会话查询只是挡流量的前一道，
//     真正的登录、权限关口在 crm-app（拦截器、KycUploadGuard）；Dockerfile 不拷这两个文件或拷错位置；
//     **数值本身合不合理**——只查上限（4k、64k、15s、10s、8k、64），不查 16、32、2、4、每秒 5 个这些名额选得对不对、内存够不够（那是实测的事，
//     见项目地图第 4 节第 13 条）；Dockerfile 只认 sed 那一行的写法，换成 COPY 一整份 nginx.conf 就看不见；crm-app 的会话查询实现对不对（AdminSessionCheckTest、PortalHttpTest 测）。
// 用法：node scripts/check-nginx.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

/** 反斜杠后面那个字：和 Nginx 一样只认 \" \' \\ \t \r \n，别的保留反斜杠（正则里的 \. 原样留下，第 4 轮） */
const unescape = (c) => ({ '"': '"', "'": "'", '\\': '\\', t: '\t', r: '\r', n: '\n' })[c] ?? '\\' + c;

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
          if (text[i] === '\\' && i + 1 < text.length) { v += unescape(text[i + 1]); i += 2; continue; }
          if (text[i] === '\n') line++;
          v += text[i++];
        }
        if (i >= text.length) throw new Error(`第 ${at} 行的引号没有配对`);
        i++;
        continue;
      }
      if (space(d) || d === ';' || d === '{' || d === '}') break;
      if (d === '\\' && i + 1 < text.length) { v += unescape(text[i + 1]); i += 2; continue; }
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

const PUBLIC_BODY_MAX = 4 * 1024;
export const BODY_TIMEOUT_MIN = 5;
const PUBLIC_TIMEOUT_MAX = 10;
const API_BODY_MAX = 64 * 1024;
const TIMEOUT_MAX = 15;
const HEADER_TIMEOUT_MAX = 10;
const HEADER_BUFFERS_MAX = 8 * 1024;
const WORKER_CONNECTIONS_MAX = 64;
const PUBLIC = ['/api/', '/api/admin/auth/', '/api/portal/auth/'];
const PROTECTED = [['/api/admin/', '/api/admin/auth/session'], ['/api/portal/', '/api/portal/auth/session']];
const KYC = '= /api/portal/kyc';
/** 第 7 批 B7-5 #161 🟡3：导入 TopUP 付款清单（页面、crm-app 都按 2 MB 判，JSON 包一层要余量）：上限 2m～2200k、整个放内存、全站同时 ≤ 2 个 */
const IMPORT = '= /api/admin/funds/restore-check/orphans/import';
const IMPORT_BODY_MIN = 2 * 1024 * 1024;
const IMPORT_BODY_MAX = 2200 * 1024;
const IMPORT_ALL_MAX = 2;

/** 查 nginx.conf（站点）+ http.conf（区）+ Dockerfile，返回问题清单 */
export function checkNginx(siteText, httpText, dockerText = '', tlsText = '') {
  const problems = [];
  let site;
  let http;
  try { site = parse(siteText); } catch (e) { return [`web/nginx.conf 解析不了：${e.message}`]; }
  try { http = parse(httpText); } catch (e) { return [`web/http.conf 解析不了：${e.message}`]; }
  const locations = site.filter((d) => d.name === 'location');
  // location 的"名字"：^~ /x 和 /x 是同一类前缀（PR #29 第 3 轮 🟢1：以前 ^~ /api/ 被当成另开的 location 误报）
  const key = (d) => (d.args[0] === '^~' ? d.args.slice(1) : d.args).join(' ');
  const loc = (k) => locations.find((d) => key(d) === k);
  const all = (d, name) => (d.children ?? []).filter((x) => x.name === name);
  const one = (d, name) => all(d, name)[0];
  const arg = (d, name) => one(d, name)?.args[0];
  const httpArg = (name) => http.find((x) => x.name === name)?.args;

  // 区：名字 → 键；map：变量 → { source, entries: [{ from, to }] }
  const zones = new Map();
  for (const d of http.filter((x) => x.name === 'limit_conn_zone')) {
    const z = d.args.find((a) => a.startsWith('zone='));
    if (z) zones.set(z.slice(5).split(':')[0], d.args[0]);
  }
  const reqZones = new Map();
  for (const d of http.filter((x) => x.name === 'limit_req_zone')) {
    const z = d.args.find((a) => a.startsWith('zone='));
    if (z) reqZones.set(z.slice(5).split(':')[0], d.args[0]);
  }
  const maps = new Map();
  for (const d of http.filter((x) => x.name === 'map')) maps.set(d.args[1], { source: d.args[0], entries: (d.children ?? []).map((x) => ({ from: x.name, to: x.args[0], n: x.args.length })) });
  // $crm_has_body："不带请求体"（Content-Length 空或 0、没有 Transfer-Encoding）→ 空串，别的 → 非空常量
  const hasBody = maps.get('$crm_has_body');
  const hasBodyOk = !!hasBody && hasBody.source === '$server_protocol:$http_content_length:$http_transfer_encoding' && hasBody.entries.length === 2
    && hasBody.entries.some((e) => e.from === '~^HTTP/1\\.[01]:0*:$' && e.to === '' && e.n === 1)
    && hasBody.entries.some((e) => e.from === 'default' && typeof e.to === 'string' && e.to !== '' && !e.to.includes('$') && e.n === 1);
  if (!hasBodyOk) problems.push('web/http.conf 的 $crm_has_body 要正好是 map "$server_protocol:$http_content_length:$http_transfer_encoding" $crm_has_body { "~^HTTP/1\\.[01]:0*:$" ""; default 1; }（只有 HTTP/1.x 不带长度才算不带请求体：HTTP/2 的请求体可以不带 Content-Length）');
  // web/tls.sh：开了 HTTP/2、HTTP/3 时 map 必须把非 HTTP/1.x 当成带请求体；server 块里不许盖掉 location 的设置（逐行找指令名，跳过注释）
  const tlsLines = tlsText.split('\n').map((l, i) => ({ l: l.replace(/^\s*#.*$/, ''), n: i + 1 }));
  const h2 = tlsLines.find(({ l }) => /\bhttp2\s+on\b|\blisten\b[^;]*\b(http2|quic)\b|\bhttp3\s+on\b/.test(l));
  if (h2 && !(hasBody?.source ?? '').startsWith('$server_protocol:')) problems.push(`web/tls.sh 第 ${h2.n} 行开了 HTTP/2 或 HTTP/3：$crm_has_body 的 map 要按 $server_protocol 把非 HTTP/1.x 一律当成带请求体（HTTP/2 不带 Content-Length 也能送请求体）`);
  for (const { l, n } of tlsLines) {
    const m = l.match(/(?:^|[\s{;])(proxy_request_buffering|client_body_in_file_only|satisfy|client_max_body_size|client_body_buffer_size|client_header_timeout|large_client_header_buffers|limit_conn|limit_req|auth_request)\s/);
    if (m) problems.push(`web/tls.sh 第 ${n} 行有 ${m[1]}：server 块里会盖掉或绕开 nginx.conf / http.conf 的设置，改那两个文件`);
  }
  const BODY = '$crm_has_body';
  // 证件上传按 IP 的键：只给带请求体的
  const kycIpKeyOk = (k) => {
    const m = maps.get(k);
    return !!m && m.source === BODY && m.entries.length === 2 && m.entries.some((e) => e.from === '' && e.to === '' && e.n === 1)
      && m.entries.some((e) => e.from === 'default' && e.to === '$binary_remote_addr' && e.n === 1);
  };

  const busyTargets = new Set();
  const unauthTargets = new Set();
  const CHECKED = new Set();
  /** 看不见的东西：include 一律不许；if 只许会话查询那一种 */
  const noHidden = (d, where, allowIf = false) => {
    CHECKED.add(d);
    for (const x of d.children ?? []) {
      if (x.name === 'include') problems.push(`${where} 里有 include（第 ${x.line} 行）：里面的设置这里看不见，不许用`);
      if (x.name === 'if') {
        const okIf = allowIf && x.args.join(' ') === '($crm_has_body = )' && (x.children ?? []).length === 1 && x.children[0].name === 'return' && x.children[0].args.join(' ') === '204';
        if (!okIf) problems.push(`${where} 里有 if（第 ${x.line} 行）：只许会话查询里的 if ($crm_has_body = "") { return 204; }`);
      }
    }
  };
  const status503 = (d, where) => {
    if (arg(d, 'limit_conn_status') !== '503') problems.push(`${where} 要 limit_conn_status 503`);
    const ep = all(d, 'error_page').find((x) => x.args[0] === '503');
    if (!ep || ep.args[1] !== '=' || !ep.args[2]?.startsWith('@')) problems.push(`${where} 要 error_page 503 = @…（回 JSON 的 BUSY）`);
    else busyTargets.add(ep.args[2]);
  };
  /** 两个 limit_conn：一个按客户端地址（ipKey 判键）、一个全站（键 $crm_has_body）；返回全站区的名字 */
  const limits = (d, where, ipKey = (k) => k === '$binary_remote_addr') => {
    const lc = all(d, 'limit_conn');
    status503(d, where);
    if (lc.length !== 2) { problems.push(`${where} 要正好两个 limit_conn（按 IP 一个、全站一个），现在 ${lc.length} 个`); return undefined; }
    if (lc[0].args[0] === lc[1].args[0]) problems.push(`${where} 的两个 limit_conn 用了同一个区 ${lc[0].args[0]}`);
    const keys = lc.map((x) => zones.get(x.args[0]));
    if (keys.some((k) => k === undefined)) problems.push(`${where} 的 limit_conn 用了 web/http.conf 里没有的区`);
    if (!keys.some((k) => k !== undefined && ipKey(k))) problems.push(`${where} 没有按客户端地址的 limit_conn（区的键不对）`);
    const whole = lc.find((x) => zones.get(x.args[0]) === BODY);
    if (!whole) problems.push(`${where} 没有全站一个计数的 limit_conn（区的键要是 $crm_has_body：只算带请求体的，键为空的请求 Nginx 不计数）`);
    for (const x of lc) if (!(Number(x.args[1]) > 0)) problems.push(`${where} 的 limit_conn ${x.args[0]} 数不对`);
    return whole?.args[0];
  };
  const timeout = (d, where, max) => {
    const t = seconds(arg(d, 'client_body_timeout'));
    // 下限（#353 审查 crm-review#87 🟢1）：调得太小，慢网客户两次发包的间隔超过它就被 Nginx 断开
    if (!(t <= max && t >= BODY_TIMEOUT_MIN)) problems.push(`${where} 要 client_body_timeout 而且不少于 ${BODY_TIMEOUT_MIN}s、不超过 ${max}s`);
  };
  const bodyInMemory = (d, where, max) => {
    const m = size(arg(d, 'client_max_body_size'));
    const b = size(arg(d, 'client_body_buffer_size'));
    if (!(m <= max)) problems.push(`${where} 的 client_max_body_size 要写、而且不超过 ${max / 1024}k（现在 ${arg(d, 'client_max_body_size') ?? '没写'}）`);
    if (!(b >= m)) problems.push(`${where} 的 client_body_buffer_size 要不小于 client_max_body_size（整个请求体放内存、不写临时文件），现在 ${arg(d, 'client_body_buffer_size') ?? '没写'}`);
  };
  /** auth_request 指向的会话查询 location */
  const session = (d, where, path) => {
    const ar = arg(d, 'auth_request');
    if (!ar || ar === 'off') { problems.push(`${where} 要 auth_request（读请求体之前先查登录）`); return; }
    const a = loc(`= ${ar}`);
    if (!a) { problems.push(`auth_request 指向的 ${ar} 没有对应的 location = ${ar}`); return; }
    noHidden(a, `location = ${ar}`, true);
    if (!one(a, 'internal')) problems.push(`location = ${ar} 要 internal（外面访问不到）`);
    if (arg(a, 'proxy_pass_request_body') !== 'off') problems.push(`location = ${ar} 要 proxy_pass_request_body off（查登录不带请求体）`);
    if (arg(a, 'client_max_body_size') !== '0') problems.push(`location = ${ar} 要 client_max_body_size 0（子请求也按主请求的长度判上限，不写就按外面的 1 MB，大上传在这里 413、登录检查当出错回 500）`);
    if (!(arg(a, 'proxy_pass') ?? '').endsWith(path)) problems.push(`location = ${ar} 要转给 crm-app 的 ${path}（${where} 用的）`);
    const ep = all(d, 'error_page').find((x) => x.args[0] === '401');
    if (!ep || ep.args[1] !== '=' || !ep.args[2]?.startsWith('@')) problems.push(`${where} 要 error_page 401 = @…（回 JSON 的 401）`);
    else unauthTargets.add(ep.args[2]);
  };
  /** try_files 跳去的命名 location */
  const target = (d, where) => {
    const tf = one(d, 'try_files');
    const t = tf?.args[tf.args.length - 1];
    if (!t?.startsWith('@')) { problems.push(`${where} 要用 try_files 跳到一个命名 location（连接数上限写在那里）`); return undefined; }
    const up = loc(t);
    if (!up) problems.push(`try_files 跳到的 ${t} 没有对应的 location`);
    return up && [up, `location ${t}`];
  };

  // /api 下面只许这几个 location；不许正则 location
  const KNOWN = new Set([...PUBLIC, ...PROTECTED.map(([p]) => p), KYC, IMPORT, '= /_crm_portal_session', '= /_crm_admin_session']);
  for (const d of locations) {
    const k = key(d);
    if (d.args[0] === '~' || d.args[0] === '~*') {
      problems.push(`location ${d.args.join(' ')}（第 ${d.line} 行）是正则 location：正则比前缀先匹配，可能盖住 /api 的设置，不许用`);
      continue;
    }
    if (KNOWN.has(k)) continue;
    const path = d.args[d.args.length - 1] ?? '';
    if (path.includes('/api') || path.includes('api/')) problems.push(`location ${d.args.join(' ')}（第 ${d.line} 行）落在 /api 下面：会绕开 /api 的上限；要加先改 scripts/check-nginx.mjs`);
  }

  // 全文件：不缓冲只许证件上传那一处；不许写临时文件、satisfy；顶层不许 include
  let kycTarget;
  const walk = (list, inLoc, file) => {
    for (const d of list) {
      if (d.name === 'proxy_request_buffering' && d.args[0] === 'off' && inLoc !== kycTarget) problems.push(`${file} 第 ${d.line} 行关了缓冲（proxy_request_buffering off）：只许证件上传那个 location 关（别处关了慢请求会一直占着 Tomcat 线程）`);
      if (d.name === 'client_body_in_file_only') problems.push(`${file} 第 ${d.line} 行有 client_body_in_file_only：请求体写临时文件，算在 web 的内存里`);
      if (d.name === 'satisfy') problems.push(`${file} 第 ${d.line} 行有 satisfy：satisfy any 会让 auth_request 失效`);
      if (d.children) walk(d.children, d.name === 'location' ? d : inLoc, file);
    }
  };
  for (const d of site) if (d.name === 'include') problems.push(`nginx.conf 顶层有 include（第 ${d.line} 行）：里面的设置这里看不见，不许用`);
  for (const d of http) if (d.name === 'include') problems.push(`http.conf 顶层有 include（第 ${d.line} 行）：里面的设置这里看不见，不许用`);

  // 免登录的
  for (const p of PUBLIC) {
    const d = loc(p);
    const w = `location ${p}`;
    if (!d) { problems.push(`没有 ${w}`); continue; }
    noHidden(d, w);
    bodyInMemory(d, w, PUBLIC_BODY_MAX);
    timeout(d, w, PUBLIC_TIMEOUT_MAX);
    const lc = all(d, 'limit_conn');
    if (lc.length !== 1 || zones.get(lc[0].args[0]) !== '$binary_remote_addr') problems.push(`${w} 要正好一个按 $binary_remote_addr 的 limit_conn，不许有全站区（没登录的人能拿全站区锁死别人）`);
    status503(d, w);
    if (!one(d, 'proxy_pass')) problems.push(`${w} 要 proxy_pass`);
    if (one(d, 'auth_request')) problems.push(`${w} 是免登录的接口，不该有 auth_request`);
  }

  // 要登录的
  const wholeZones = [];
  for (const [p, path] of PROTECTED) {
    const d = loc(p);
    const w = `location ${p}`;
    if (!d) { problems.push(`没有 ${w}`); continue; }
    noHidden(d, w);
    if (all(d, 'limit_conn').length) problems.push(`${w} 自己不许有 limit_conn（在登录检查之前算数，没登录的也占名额）：写在 try_files 跳到的命名 location 里`);
    if (!(size(arg(d, 'client_max_body_size')) <= API_BODY_MAX)) problems.push(`${w} 的 client_max_body_size 要写、而且不超过 64k`);
    session(d, w, path);
    const t = target(d, w);
    if (t) {
      const [up, uw] = t;
      noHidden(up, uw);
      bodyInMemory(up, uw, API_BODY_MAX);
      timeout(up, uw, TIMEOUT_MAX);
      const z = limits(up, uw);
      if (z) wholeZones.push([z, uw]);
      if (!one(up, 'proxy_pass')) problems.push(`${uw} 要 proxy_pass`);
    }
  }
  if (wholeZones.length === 2 && wholeZones[0][0] === wholeZones[1][0]) problems.push(`${wholeZones[0][1]} 和 ${wholeZones[1][1]} 的全站区是同一个 ${wholeZones[0][0]}：后台和门户要分开（门户客户自己能注册，挤满了不能连带后台）`);

  // 导入付款清单（B7-5）：同 /api/admin/ 的规矩，只是上限放到 2200k、全站名额单独一个区且 ≤ 2
  const imp = loc(IMPORT);
  if (!imp) problems.push(`没有 location ${IMPORT}`);
  else {
    const w = `location ${IMPORT}`;
    noHidden(imp, w);
    if (all(imp, 'limit_conn').length) problems.push(`${w} 自己不许有 limit_conn（在登录检查之前算数，没登录的也占名额）：写在 try_files 跳到的命名 location 里`);
    const m = size(arg(imp, 'client_max_body_size'));
    if (!(m >= IMPORT_BODY_MIN && m <= IMPORT_BODY_MAX)) problems.push(`${w} 的 client_max_body_size 要在 2m～2200k（页面说文件最大 2 MB，JSON 包一层要余量），现在 ${arg(imp, 'client_max_body_size') ?? '没写'}`);
    session(imp, w, '/api/admin/auth/session');
    const t = target(imp, w);
    if (t) {
      const [up, uw] = t;
      noHidden(up, uw);
      bodyInMemory(up, uw, IMPORT_BODY_MAX);
      if (!(size(arg(up, 'client_max_body_size')) >= IMPORT_BODY_MIN)) problems.push(`${uw} 的 client_max_body_size 不能小于 2m（页面说文件最大 2 MB）`);
      timeout(up, uw, TIMEOUT_MAX);
      const z = limits(up, uw);
      if (z && wholeZones.some(([x]) => x === z)) problems.push(`${uw} 的全站区 ${z} 和后台 / 门户共用：导入要单独一个区（名额 ≤ ${IMPORT_ALL_MAX}）`);
      const n = Number(all(up, 'limit_conn').find((x) => x.args[0] === z)?.args[1]);
      if (z && !(n <= IMPORT_ALL_MAX)) problems.push(`${uw} 的全站名额要不超过 ${IMPORT_ALL_MAX}（每个请求体整个放内存，2200k × 名额算在 web 的 16 MB 里）`);
      if (!one(up, 'proxy_pass')) problems.push(`${uw} 要 proxy_pass`);
    }
  }

  // 证件上传
  const kyc = loc(KYC);
  if (!kyc) problems.push(`没有 location ${KYC}`);
  else {
    const w = `location ${KYC}`;
    noHidden(kyc, w);
    if (all(kyc, 'limit_conn').length) problems.push(`${w} 自己不许有 limit_conn（在登录检查之前算数，没登录的也占名额）：写在 try_files 跳到的命名 location 里`);
    const lr = one(kyc, 'limit_req');
    const lrZone = lr?.args.find((a) => a.startsWith('zone='))?.slice(5);
    if (!lr || reqZones.get(lrZone) !== '$binary_remote_addr') problems.push(`${w} 要按 $binary_remote_addr 的 limit_req（限"问会话"的次数，和上传名额分开）`);
    session(kyc, w, '/api/portal/auth/session');
    const t = target(kyc, w);
    if (t) {
      const [up, uw] = t;
      kycTarget = up;
      noHidden(up, uw);
      if (arg(up, 'proxy_request_buffering') !== 'off') problems.push(`${uw} 要 proxy_request_buffering off（先缓冲时 30 MB 写进临时目录、算在 web 的 16 MB 里，被 OOM 杀）`);
      if (arg(up, 'proxy_http_version') !== '1.1') problems.push(`${uw} 要 proxy_http_version 1.1（不缓冲时转分块上传要 1.1；1.0 下 413 会卡 60 秒）`);
      if (!one(up, 'proxy_pass')) problems.push(`${uw} 要 proxy_pass`);
      if (!(size(arg(up, 'client_max_body_size')) > 0)) problems.push(`${uw} 要写 client_max_body_size（分块上传在这里边收边判）`);
      timeout(up, uw, TIMEOUT_MAX);
      // 客户与门户第 4 条（Amos 01-01 定上传总时限 300 秒，只在 crm-app 判）：往 crm-app 写两次之间、传完等回话的超时不许比默认的 60 秒短，
      // 调短了慢网或加密大文件时 Nginx 会比 crm-app 先断（依据见遗留 客户与门户/零散.md"上传时限"一行）
      for (const k of ['proxy_send_timeout', 'proxy_read_timeout']) {
        const v = seconds(arg(up, k));
        if (!(v >= 60)) problems.push(`${uw} 要写 ${k} 而且不少于 60s（上传总时长只在 crm-app 判，Nginx 不能先断）`);
      }
      limits(up, uw, kycIpKeyOk);
    }
  }
  walk(site, undefined, 'web/nginx.conf');
  walk(http, undefined, 'web/http.conf');

  // 请求头、worker_connections
  const ht = seconds(httpArg('client_header_timeout')?.[0]);
  if (!(ht <= HEADER_TIMEOUT_MAX)) problems.push(`web/http.conf 要 client_header_timeout 而且不超过 ${HEADER_TIMEOUT_MAX}s（请求头没收完的连接 limit_conn 管不到）`);
  const lb = httpArg('large_client_header_buffers');
  if (!lb || !(Number(lb[0]) * size(lb[1]) <= HEADER_BUFFERS_MAX)) problems.push(`web/http.conf 要 large_client_header_buffers 而且块数 × 块大小不超过 8k（默认 4 × 8k）`);
  let wc;
  for (const line of dockerText.split('\n')) {
    const at = line.indexOf('worker_connections  ');
    if (!line.trimStart().startsWith('RUN sed') || at < 0 || !line.includes('grep -q')) continue;
    let num = '';
    for (const ch of line.slice(at + 'worker_connections  '.length)) { if (ch >= '0' && ch <= '9') num += ch; else break; }
    if (num) wc = Number(num);
  }
  if (!(wc <= WORKER_CONNECTIONS_MAX)) problems.push(`web/Dockerfile 要用 RUN sed 把 worker_connections 改成不超过 ${WORKER_CONNECTIONS_MAX} 的数并 grep 核对（镜像默认 1024；请求头没收完的连接只能靠它兜住）`);

  // 追踪号
  for (const d of locations) {
    if (!one(d, 'proxy_pass')) continue;
    const ok = all(d, 'proxy_set_header').some((x) => x.args[0].toLowerCase() === 'x-trace-id' && x.args[1] === '$request_id');
    if (!ok) problems.push(`location ${d.args.join(' ')}（第 ${d.line} 行）转给 crm-app 时要 proxy_set_header X-Trace-Id $request_id（和 BUSY 回的 traceId 同一个值）`);
  }
  for (const t of busyTargets) {
    const b = loc(t);
    const ret = b && one(b, 'return');
    if (!ret || ret.args[0] !== '503' || !(ret.args[1] ?? '').includes('"traceId":"$request_id"') || !(ret.args[1] ?? '').includes('"code":"BUSY"')) {
      problems.push(`${t} 要 return 503 带 "code":"BUSY" 和 "traceId":"$request_id" 的 JSON`);
    }
  }
  for (const t of unauthTargets) {
    const b = loc(t);
    const ret = b && one(b, 'return');
    if (!ret || ret.args[0] !== '401' || !(ret.args[1] ?? '').includes('"traceId":"$request_id"') || !(ret.args[1] ?? '').includes('"code":')) {
      problems.push(`${t} 要 return 401 带 "code" 和 "traceId":"$request_id" 的 JSON`);
    }
  }
  return [...new Set(problems)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
  const read = (f) => readFileSync(join(root, f), 'utf8');
  const problems = checkNginx(read('web/nginx.conf'), read('web/http.conf'), read('web/Dockerfile'), read('web/tls.sh'));
  if (problems.length) {
    console.error(`web 的 Nginx 配置有 ${problems.length} 处问题：`);
    for (const p of problems) console.error(`  - ${p}`);
    process.exit(1);
  }
  console.log('web 的 Nginx 配置：免登录的 4 KB + 按 IP、要登录的先查会话 + 64 KB + 两个上限、证件上传不缓冲 + 先查登录 + 两个上限、请求头和连接数、追踪号，都在');
}
