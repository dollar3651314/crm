// scripts/check-nginx.test.mjs 是 scripts/check-nginx.mjs 的测试（node --test scripts/）。反例都是在真的 web/nginx.conf、web/http.conf、web/Dockerfile、web/tls.sh 上改一处，看检查报不报。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { checkNginx, parse, size, seconds, tokens } from './check-nginx.mjs';

const SITE = readFileSync(new URL('../web/nginx.conf', import.meta.url), 'utf8');
const HTTP = readFileSync(new URL('../web/http.conf', import.meta.url), 'utf8');
const DOCKER = readFileSync(new URL('../web/Dockerfile', import.meta.url), 'utf8');
const TLS = readFileSync(new URL('../web/tls.sh', import.meta.url), 'utf8');

/** 把 SITE 里的 from（必须正好出现一次）换成 to，跑检查，返回问题清单拼成的一行 */
function site(from, to) {
  assert.equal(SITE.split(from).length, 2, `改不了：${from} 在 nginx.conf 里不是正好一处`);
  return checkNginx(SITE.replace(from, to), HTTP, DOCKER, TLS).join('\n');
}
/** 在 head（必须正好一处，通常是 "location xxx {"）后面第一次出现的 from 换成 to */
function siteIn(head, from, to) {
  assert.equal(SITE.split(head).length, 2, `找不到唯一的 ${head}`);
  const at = SITE.indexOf(head);
  const i = SITE.indexOf(from, at);
  const end = SITE.indexOf('\n}\n', at);
  assert.ok(i > at && i < end, `${head} 里没有 ${from}`);
  return checkNginx(SITE.slice(0, i) + to + SITE.slice(i + from.length), HTTP, DOCKER, TLS).join('\n');
}
function httpConf(from, to) {
  assert.equal(HTTP.split(from).length, 2, `改不了：${from} 在 http.conf 里不是正好一处`);
  return checkNginx(SITE, HTTP.replace(from, to), DOCKER, TLS).join('\n');
}
function tls(from, to, http = HTTP) {
  assert.equal(TLS.split(from).length, 2, `改不了：${from} 在 tls.sh 里不是正好一处`);
  return checkNginx(SITE, http, DOCKER, TLS.replace(from, to)).join('\n');
}
function docker(from, to) {
  assert.equal(DOCKER.split(from).length, 2, `改不了：${from} 在 Dockerfile 里不是正好一处`);
  return checkNginx(SITE, HTTP, DOCKER.replace(from, to), TLS).join('\n');
}

test('仓库里现在的配置通过', () => {
  assert.deepEqual(checkNginx(SITE, HTTP, DOCKER, TLS), []);
});

test('分词：注释、引号里的字不算指令；引号里的 # 和 ; 原样保留', () => {
  const d = parse('a "x # y;" z; # b c;\nlocation /p { return 200 \'{"k":"v"}\'; }');
  assert.deepEqual(d.map((x) => x.name), ['a', 'location']);
  assert.deepEqual(d[0].args, ['x # y;', 'z']);
  // 反斜杠和 Nginx 一样：\" \\ 去掉转义，别的（正则里的 \.）原样保留（第 4 轮）
  assert.deepEqual(tokens('"~^a\\.b" "x\\"y" c\\\\d').map((t) => t.v), ['~^a\\.b', 'x"y', 'c\\d']);
  assert.equal(d[1].children[0].args[1], '{"k":"v"}');
  assert.throws(() => tokens('a "b;'), /引号没有配对/);
  assert.throws(() => parse('location / { a;'), /少了一个/);
});

test('大小、时长的单位', () => {
  assert.equal(size('64k'), 65536);
  assert.equal(size('1m'), 1048576);
  assert.equal(size('100'), 100);
  assert.ok(Number.isNaN(size('6x4k')));
  assert.equal(seconds('15s'), 15);
  assert.equal(seconds('1m'), 60);
  assert.equal(seconds('15'), 15);
});

test('写成 location ^~ /api/ 和 location /api/ 一样认（PR #29 第 3 轮 🟢1：以前误报"落在 /api 下面"）', () => {
  assert.deepEqual(checkNginx(SITE.replace('location /api/ {', 'location ^~ /api/ {'), HTTP, DOCKER), []);
  assert.deepEqual(checkNginx(SITE.replace('location /api/portal/ {', 'location ^~ /api/portal/ {'), HTTP, DOCKER), []);
});

test('绕过：证件上传去掉不缓冲——删掉、写成 on、只留在注释里、写进字符串都拦', () => {
  assert.match(site('  proxy_request_buffering off;\n', ''), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  proxy_request_buffering on;\n'), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  # proxy_request_buffering off;\n'), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  set $x "proxy_request_buffering off;";\n'), /proxy_request_buffering off/);
});

test('绕过：别的 location 关缓冲、client_body_in_file_only、satisfy、顶层 include（PR #29 第 3 轮 🟢1）', () => {
  assert.match(siteIn('location @admin_api {', '  client_body_timeout 15s;\n', '  client_body_timeout 15s;\n  proxy_request_buffering off;\n'), /关了缓冲/);
  assert.match(siteIn('location /api/admin/auth/ {', '  client_body_timeout 10s;\n', '  client_body_timeout 10s;\n  proxy_request_buffering off;\n'), /关了缓冲/);
  assert.match(site('location /admin/ {', 'location /admin/ {\n  proxy_request_buffering off;'), /关了缓冲/);
  assert.match(siteIn('location @portal_api {', '  client_body_timeout 15s;\n', '  client_body_timeout 15s;\n  client_body_in_file_only clean;\n'), /client_body_in_file_only/);
  assert.match(site('client_max_body_size 1m;\n', 'client_max_body_size 1m;\nclient_body_in_file_only on;\n'), /client_body_in_file_only/);
  assert.match(site('location /admin/ {', 'location /admin/ {\n  satisfy any;'), /satisfy/);
  assert.match(site('client_max_body_size 1m;\n', 'client_max_body_size 1m;\ninclude /etc/nginx/extra.conf;\n'), /顶层有 include/);
});

test('绕过：证件上传的超时、HTTP 1.1、连接数上限、限次', () => {
  const kycTimeout = '  proxy_request_buffering off;\n  client_body_timeout 15s;\n';
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n'), /client_body_timeout/);
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n  client_body_timeout 60s;\n'), /client_body_timeout/);
  // #353 审查 crm-review#87 🟢1：client_body_timeout 也有下限（不少于 5 秒），调太小慢网客户两次发包之间就被断
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n  client_body_timeout 4s;\n'), /不少于 5s/);
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n  client_body_timeout 0;\n'), /不少于 5s/);
  assert.equal(site(kycTimeout, '  proxy_request_buffering off;\n  client_body_timeout 5s;\n'), '', '5 秒可以');
  assert.match(siteIn('location /api/ {', '  client_body_timeout 10s;\n', '  client_body_timeout 1s;\n'), /不少于 5s/);
  assert.match(site('  proxy_http_version 1.1;\n', ''), /proxy_http_version 1\.1/);
  // 客户与门户第 4 条：往 crm-app 写、等回话的超时不许比 60 秒短、不许不写
  for (const k of ['proxy_send_timeout', 'proxy_read_timeout']) {
    assert.match(site(`  ${k} 60s;\n`, `  ${k} 30s;\n`), new RegExp(`${k} 而且不少于 60s`));
    assert.match(site(`  ${k} 60s;\n`, ''), new RegExp(`${k} 而且不少于 60s`));
    assert.match(site(`  ${k} 60s;\n`, `  ${k} 59;\n`), new RegExp(`${k} 而且不少于 60s`));
    assert.equal(site(`  ${k} 60s;\n`, `  ${k} 5m;\n`), '', '调长可以');
  }
  assert.match(site('  limit_conn crm_kyc_all 4;\n', ''), /正好两个 limit_conn/);
  assert.match(site('  limit_conn crm_kyc_ip 2;\n', ''), /正好两个 limit_conn/);
  assert.match(site('  limit_conn crm_kyc_all 4;\n', '  limit_conn crm_kyc_ip 4;\n'), /同一个区/);
  assert.match(site('  limit_conn crm_kyc_all 4;\n', '  limit_conn crm_kyc_nope 4;\n'), /没有的区/);
  assert.match(siteIn('location @kyc_upload {', '  limit_conn_status 503;\n', ''), /limit_conn_status 503/);
  // 🟢2：问会话的次数
  assert.match(site('  limit_req zone=crm_kyc_auth burst=20 nodelay;\n', ''), /limit_req/);
  assert.match(httpConf('limit_req_zone $binary_remote_addr zone=crm_kyc_auth', 'limit_req_zone $crm_has_body zone=crm_kyc_auth'), /limit_req/);
});

test('绕过：证件上传按 IP 的键改回谁都算（GET 看状态也占上传名额，🟢6）、全站区换成别的键', () => {
  assert.match(httpConf('limit_conn_zone $crm_kyc_ip_key zone=crm_kyc_ip:1m;', 'limit_conn_zone $binary_remote_addr zone=crm_kyc_ip:1m;'), /@kyc_upload 没有按客户端地址/);
  assert.match(httpConf('  default $binary_remote_addr;\n', '  default $remote_port;\n'), /@kyc_upload 没有按客户端地址/);
  assert.match(httpConf('limit_conn_zone $crm_has_body zone=crm_kyc_all:1m;', 'limit_conn_zone $server_name zone=crm_kyc_all:1m;'), /@kyc_upload 没有全站一个计数/);
  assert.match(httpConf('limit_conn_zone $binary_remote_addr zone=crm_api_ip:1m;', 'limit_conn_zone $remote_port zone=crm_api_ip:1m;'), /@admin_api 没有按客户端地址/);
});

test('绕过：$crm_has_body 的 map 改了源、多了分支、"不带"那条改了（第 3 轮 🟡1：GET 也能带请求体，只能按长度判）', () => {
  const src = 'map "$server_protocol:$http_content_length:$http_transfer_encoding" $crm_has_body {';
  assert.match(httpConf(src, 'map $request_method $crm_has_body {'), /crm_has_body 要正好是/);
  assert.match(httpConf('  "~^HTTP/1\\.[01]:0*:$" "";\n', '  "~^HTTP/1\\.[01]:0*:$" "";\n  GET "";\n'), /crm_has_body 要正好是/);
  assert.match(httpConf('  "~^HTTP/1\\.[01]:0*:$" "";\n', '  "~^HTTP/1\\.[01]:[0-9]*:$" "";\n'), /crm_has_body 要正好是/);
  assert.match(httpConf('  default 1;\n', '  default $host;\n'), /crm_has_body 要正好是/);
});

test('绕过：$crm_has_body 不看协议（第 4 轮 🔴1：HTTP/2 不带 Content-Length 也能送请求体）、协议写成任意、正则里的 \\. 写成 .', () => {
  const noProto = (h) => h.replace('map "$server_protocol:$http_content_length:$http_transfer_encoding" $crm_has_body {', 'map "$http_content_length:$http_transfer_encoding" $crm_has_body {')
    .replace('  "~^HTTP/1\\.[01]:0*:$" "";\n', '  "~^0*:$" "";\n');
  const r = checkNginx(SITE, noProto(HTTP), DOCKER, TLS).join('\n');
  assert.match(r, /crm_has_body 要正好是/);
  assert.match(r, /tls\.sh 第 \d+ 行开了 HTTP\/2/);
  assert.match(httpConf('  "~^HTTP/1\\.[01]:0*:$" "";\n', '  "~^[^:]*:0*:$" "";\n'), /crm_has_body 要正好是/);
  assert.match(httpConf('  "~^HTTP/1\\.[01]:0*:$" "";\n', '  "~^HTTP/1.[01]:0*:$" "";\n'), /crm_has_body 要正好是/);
  // tls.sh 换个写法开 HTTP/2、HTTP/3 也认得出来
  assert.match(tls('  http2 on;\n', '  listen 8443 ssl http2;\n', noProto(HTTP)), /开了 HTTP\/2/);
  assert.match(tls('  http2 on;\n', '  listen 443 quic reuseport;\n', noProto(HTTP)), /开了 HTTP\/2/);
  // 注释里的不算
  assert.doesNotMatch(tls('  http2 on;\n', '  # http2 on;\n', noProto(HTTP)), /开了 HTTP\/2/);
});

test('绕过：http.conf、tls.sh 里写关缓冲、写临时文件、satisfy、include、上限（第 4 轮 🔴1：以前只查 nginx.conf）', () => {
  assert.match(httpConf('client_header_timeout 10s;', 'client_header_timeout 10s;\nproxy_request_buffering off;'), /关了缓冲/);
  assert.match(httpConf('client_header_timeout 10s;', 'client_header_timeout 10s;\nclient_body_in_file_only on;'), /client_body_in_file_only/);
  assert.match(httpConf('client_header_timeout 10s;', 'client_header_timeout 10s;\nsatisfy any;'), /satisfy/);
  assert.match(httpConf('client_header_timeout 10s;', 'client_header_timeout 10s;\ninclude /etc/nginx/x.conf;'), /http\.conf 顶层有 include/);
  for (const d of ['proxy_request_buffering off;', 'client_max_body_size 100m;', 'limit_conn crm_pub_ip 1000;', 'satisfy any;', 'large_client_header_buffers 8 64k;']) {
    assert.match(tls('  http2 on;\n', `  http2 on;\n  ${d}\n`), /web\/tls\.sh 第 \d+ 行有/, d);
  }
  assert.doesNotMatch(tls('  http2 on;\n', '  http2 on;\n  # client_max_body_size 100m;\n'), /web\/tls\.sh 第 \d+ 行有/);
});

test('绕过：免登录的接口加回全站区、上限调大、缓冲比上限小、超时调长、去掉按 IP 的上限、加 auth_request（🟡1）', () => {
  const pub = 'location /api/portal/auth/ {';
  assert.match(siteIn(pub, '  limit_conn crm_pub_ip 16;\n', '  limit_conn crm_pub_ip 16;\n  limit_conn crm_admin_all 64;\n'), /不许有全站区/);
  assert.match(siteIn(pub, '  limit_conn crm_pub_ip 16;\n', '  limit_conn crm_admin_all 16;\n'), /不许有全站区/);
  assert.match(siteIn(pub, '  limit_conn crm_pub_ip 16;\n', ''), /不许有全站区/);
  assert.match(siteIn(pub, '  client_max_body_size 4k;\n', '  client_max_body_size 64k;\n'), /不超过 4k/);
  assert.match(siteIn('location /api/admin/auth/ {', '  client_body_buffer_size 4k;\n', '  client_body_buffer_size 1k;\n'), /client_body_buffer_size/);
  assert.match(siteIn('location /api/ {', '  client_body_timeout 10s;\n', '  client_body_timeout 15s;\n'), /不超过 10s/);
  assert.match(siteIn(pub, '  limit_conn_status 503;\n', '  limit_conn_status 503;\n  auth_request /_crm_portal_session;\n'), /不该有 auth_request/);
});

test('绕过：要登录的接口把 limit_conn 挪回外面、去掉 auth_request、会话查询转错、两边共用一个全站区、上限调大（🟡1）', () => {
  assert.match(siteIn('location /api/admin/ {', '  auth_request /_crm_admin_session;\n', '  auth_request /_crm_admin_session;\n  limit_conn crm_api_ip 16;\n'), /location \/api\/admin\/ 自己不许有 limit_conn/);
  assert.match(siteIn('location /api/admin/ {', '  auth_request /_crm_admin_session;\n', ''), /location \/api\/admin\/ 要 auth_request/);
  assert.match(siteIn('location /api/portal/ {', '  auth_request /_crm_portal_session;\n', '  auth_request /_crm_admin_session;\n'), /要转给 crm-app 的 \/api\/portal\/auth\/session/);
  assert.match(site('  limit_conn crm_portal_all 32;\n', '  limit_conn crm_admin_all 32;\n'), /全站区是同一个/);
  assert.match(site('  limit_conn crm_admin_all 32;\n', ''), /@admin_api 要正好两个 limit_conn/);
  assert.match(siteIn('location @portal_api {', '  client_max_body_size 64k;\n', '  client_max_body_size 1m;\n'), /不超过 64k/);
  assert.match(siteIn('location /api/admin/ {', '  error_page 401 = @admin_unauth;\n', ''), /error_page 401/);
  assert.match(siteIn('location /api/admin/ {', '  try_files /__crm_admin_api__ @admin_api;\n', '  proxy_pass http://crm-app:8080;\n  proxy_set_header X-Trace-Id $request_id;\n'), /try_files/);
});

test('绕过：会话查询 location 不是 internal、带请求体、沿用 1 MB、if 改成别的条件或多做事', () => {
  const sess = 'location = /_crm_admin_session {';
  assert.match(siteIn(sess, '  internal;\n', ''), /internal/);
  assert.match(siteIn(sess, '  proxy_pass_request_body off;\n', ''), /proxy_pass_request_body off/);
  assert.match(siteIn('location = /_crm_portal_session {', '  client_max_body_size 0;\n', '  client_max_body_size 1m;\n'), /client_max_body_size 0/);
  assert.match(siteIn(sess, '  if ($crm_has_body = "") {\n', '  if ($request_method = GET) {\n'), /里有 if/);
  assert.match(siteIn(sess, '    return 204;\n', '    return 204;\n    set $x 1;\n'), /里有 if/);
  assert.match(siteIn('location @admin_api {', '  client_body_timeout 15s;\n', '  client_body_timeout 15s;\n  if ($crm_has_body = "") { return 204; }\n'), /里有 if/);
  assert.match(siteIn('location = /api/portal/kyc {', '  auth_request /_crm_portal_session;\n', '  auth_request /_crm_portal_session;\n  include /etc/nginx/x.conf;\n'), /里有 include/);
});

test('绕过：在 /api 下面另开 location、正则 location', () => {
  assert.match(site('location /admin/ {', 'location ^~ /api/portal/x/ { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /落在 \/api 下面/);
  assert.match(site('location /admin/ {', 'location = /api/portal/auth/login { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /落在 \/api 下面/);
  assert.match(site('location /admin/ {', 'location ~ ^/a.i/ { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /正则 location/);
});

test('绕过：请求头超时和缓冲调大、worker_connections 调大或删掉（🟡2）', () => {
  assert.match(httpConf('client_header_timeout 10s;', 'client_header_timeout 60s;'), /client_header_timeout/);
  assert.match(httpConf('client_header_timeout 10s;', '# client_header_timeout 10s;'), /client_header_timeout/);
  assert.match(httpConf('large_client_header_buffers 4 2k;', 'large_client_header_buffers 4 4k;'), /large_client_header_buffers/);
  assert.match(httpConf('large_client_header_buffers 4 2k;', ''), /large_client_header_buffers/);
  assert.match(docker("worker_connections  64;/' /etc/nginx/nginx.conf && grep -q '^ *worker_connections  64;'", "worker_connections  128;/' /etc/nginx/nginx.conf && grep -q '^ *worker_connections  128;'"), /worker_connections/);
  assert.match(docker("RUN sed -i 's/^\\( *\\)worker_connections", "# RUN sed -i 's/^\\( *\\)worker_connections"), /worker_connections/);
});

test('绕过：BUSY、401 不带 traceId、某个转发不传 X-Trace-Id', () => {
  assert.match(site('"提交的人太多，请稍后再试","traceId":"$request_id"}', '"提交的人太多，请稍后再试"}'), /traceId/);
  assert.match(site('"code":"$crm_admin_401","message":"请重新登录","traceId":"$request_id"}', '"code":"$crm_admin_401","message":"请重新登录"}'), /@admin_unauth 要 return 401/);
  assert.match(siteIn('location @portal_api {', '  proxy_set_header X-Trace-Id $request_id;\n', ''), /@portal_api.*X-Trace-Id/);
});

test('第 7 批 B7-5 #161 🟡3：导入付款清单单开 location——上限调大 / 调小、缓冲小于上限、全站名额调大或和后台共用、去掉会话查询都拦', () => {
  const head = 'location = /api/admin/funds/restore-check/orphans/import {';
  assert.match(siteIn(head, '  client_max_body_size 2200k;\n', '  client_max_body_size 10m;\n'), /2m～2200k/);
  assert.match(siteIn(head, '  client_max_body_size 2200k;\n', '  client_max_body_size 64k;\n'), /2m～2200k/);
  assert.match(siteIn(head, '  auth_request /_crm_admin_session;\n', ''), /auth_request/);
  assert.match(siteIn('location @orphan_import {', '  client_body_buffer_size 2200k;\n', '  client_body_buffer_size 64k;\n'), /client_body_buffer_size/);
  assert.match(siteIn('location @orphan_import {', '  client_max_body_size 2200k;\n', '  client_max_body_size 64k;\n'), /不能小于 2m/);
  assert.match(siteIn('location @orphan_import {', '  limit_conn crm_import_all 2;\n', '  limit_conn crm_import_all 8;\n'), /全站名额要不超过 2/);
  assert.match(siteIn('location @orphan_import {', '  limit_conn crm_import_all 2;\n', '  limit_conn crm_admin_all 2;\n'), /共用/);
  assert.match(site(head, 'location = /api/admin/funds/restore-check/orphans/importx {'), /落在 \/api 下面|没有 location = \/api\/admin\/funds/);
});
