// scripts/check-nginx.mjs 的测试（node --test scripts/）。反例都是在真的 web/nginx.conf、web/http.conf 上改一处，看检查报不报。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { checkNginx, parse, size, seconds, tokens } from './check-nginx.mjs';

const SITE = readFileSync(new URL('../web/nginx.conf', import.meta.url), 'utf8');
const HTTP = readFileSync(new URL('../web/http.conf', import.meta.url), 'utf8');

/** 把 SITE 里的 from（必须正好出现一次）换成 to，跑检查，返回问题清单拼成的一行 */
function site(from, to) {
  assert.equal(SITE.split(from).length, 2, `改不了：${from} 在 nginx.conf 里不是正好一处`);
  return checkNginx(SITE.replace(from, to), HTTP).join('\n');
}
function httpConf(from, to) {
  assert.equal(HTTP.split(from).length, 2, `改不了：${from} 在 http.conf 里不是正好一处`);
  return checkNginx(SITE, HTTP.replace(from, to)).join('\n');
}

test('仓库里现在的配置通过', () => {
  assert.deepEqual(checkNginx(SITE, HTTP), []);
});

test('分词：注释、引号里的字不算指令；引号里的 # 和 ; 原样保留', () => {
  const d = parse('a "x # y;" z; # b c;\nlocation /p { return 200 \'{"k":"v"}\'; }');
  assert.deepEqual(d.map((x) => x.name), ['a', 'location']);
  assert.deepEqual(d[0].args, ['x # y;', 'z']);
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

test('绕过：证件上传去掉不缓冲——删掉、写成 on、只留在注释里都拦', () => {
  assert.match(site('  proxy_request_buffering off;\n', ''), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  proxy_request_buffering on;\n'), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  # proxy_request_buffering off;\n'), /proxy_request_buffering off/);
  assert.match(site('  proxy_request_buffering off;\n', '  set $x "proxy_request_buffering off;";\n'), /proxy_request_buffering off/);
});

test('绕过：证件上传的超时、HTTP 1.1、连接数上限', () => {
  const kycTimeout = '  proxy_request_buffering off;\n  client_body_timeout 15s;\n';
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n'), /client_body_timeout/);
  assert.match(site(kycTimeout, '  proxy_request_buffering off;\n  client_body_timeout 60s;\n'), /client_body_timeout/);
  assert.match(site('  proxy_http_version 1.1;\n', ''), /proxy_http_version 1\.1/);
  assert.match(site('  limit_conn crm_kyc_all 4;\n', ''), /正好两个 limit_conn/);
  assert.match(site('  limit_conn crm_kyc_ip 2;\n', ''), /正好两个 limit_conn/);
  assert.match(site('  limit_conn crm_kyc_all 4;\n', '  limit_conn crm_kyc_ip 4;\n'), /同一个区/);
  assert.match(site('  limit_conn crm_kyc_all 4;\n', '  limit_conn crm_kyc_nope 4;\n'), /没有的区/);
  assert.match(site('  limit_conn crm_kyc_ip 2;\n  limit_conn crm_kyc_all 4;\n  limit_conn_status 503;\n  error_page 503 = @busy;\n  error_page 413 = @doc_too_large;\n  proxy_pass',
    '  limit_conn crm_kyc_ip 2;\n  limit_conn crm_kyc_all 4;\n  error_page 413 = @doc_too_large;\n  proxy_pass'), /limit_conn_status 503/);
});

test('绕过：全站区的键换成可能为空的变量、map 加了别的分支，都不算"全站一个计数"', () => {
  assert.match(httpConf('limit_conn_zone $crm_whole_site zone=crm_kyc_all:1m;', 'limit_conn_zone $server_name zone=crm_kyc_all:1m;'), /全站一个计数/);
  assert.match(httpConf('  default all;\n', '  default all;\n  example.test "";\n'), /全站一个计数/);
  assert.match(httpConf('  default all;\n', '  default $host;\n'), /全站一个计数/);
  assert.match(httpConf('limit_conn_zone $binary_remote_addr zone=crm_kyc_ip:1m;', 'limit_conn_zone $remote_port zone=crm_kyc_ip:1m;'), /客户端地址/);
});

test('绕过：limit_conn 挪回精确 location（没登录的也占名额）、去掉 auth_request、登录检查的 location 不是 internal、带请求体或沿用 1 MB 上限', () => {
  assert.match(site('  auth_request /_crm_portal_session;\n', '  auth_request /_crm_portal_session;\n  limit_conn crm_kyc_ip 2;\n'), /自己不许有 limit_conn/);
  assert.match(site('  auth_request /_crm_portal_session;\n', ''), /要 auth_request/);
  assert.match(site('  auth_request /_crm_portal_session;\n', '  auth_request off;\n'), /要 auth_request/);
  assert.match(site('  internal;\n', ''), /internal/);
  assert.match(site('  proxy_pass_request_body off;\n', ''), /proxy_pass_request_body off/);
  // 子请求沿用外面的 1 MB：大于 1 MB 的上传登录检查 413、回 500（PR #29 第 2 轮实测发现）
  assert.match(site('  client_max_body_size 0;\n', ''), /client_max_body_size 0/);
  assert.match(site('  client_max_body_size 0;\n', '  client_max_body_size 1m;\n'), /client_max_body_size 0/);
  assert.match(site('proxy_pass http://crm-app:8080/api/portal/auth/session;', 'proxy_pass http://crm-app:8080/api/portal/auth/me;'), /auth\/session/);
  assert.match(site('  try_files /__crm_kyc_upload__ @kyc_upload;\n', '  proxy_pass http://crm-app:8080;\n'), /try_files/);
});

test('绕过：/api/ 上限调大、缓冲比上限小、关缓冲、去掉超时或连接数上限', () => {
  assert.match(site('  client_max_body_size 64k;\n', '  client_max_body_size 1m;\n'), /不超过 64k/);
  assert.match(site('  client_max_body_size 64k;\n', ''), /不超过 64k/);
  assert.match(site('  client_body_buffer_size 64k;\n', '  client_body_buffer_size 16k;\n'), /client_body_buffer_size/);
  assert.match(site('  client_body_buffer_size 64k;\n', '  client_body_buffer_size 64k;\n  proxy_request_buffering off;\n'), /不许关缓冲/);
  assert.match(site('  limit_conn crm_api_all 64;\n', ''), /location \/api\/ 要正好两个 limit_conn/);
  assert.match(site('  client_body_buffer_size 64k;\n  client_body_timeout 15s;\n', '  client_body_buffer_size 64k;\n'), /location \/api\/ 要 client_body_timeout/);
});

test('绕过：在 /api 下面另开 location、正则 location、location 里套 if / include', () => {
  assert.match(site('location /admin/ {', 'location ^~ /api/portal/ { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /落在 \/api 下面/);
  assert.match(site('location /admin/ {', 'location = /api/portal/auth/login { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /落在 \/api 下面/);
  assert.match(site('location /admin/ {', 'location ~ ^/a.i/ { proxy_pass http://crm-app:8080; proxy_set_header X-Trace-Id $request_id; }\nlocation /admin/ {'), /正则 location/);
  assert.match(site('  client_body_buffer_size 64k;\n', '  client_body_buffer_size 64k;\n  if ($http_x) { set $y 1; }\n'), /里有 if/);
  assert.match(site('  proxy_http_version 1.1;\n', '  proxy_http_version 1.1;\n  include /etc/nginx/extra.conf;\n'), /里有 include/);
});

test('绕过：BUSY 不带 traceId、某个转发不传 X-Trace-Id', () => {
  assert.match(site(',"traceId":"$request_id"}\';\n}\nlocation @kyc_unauth', '}\';\n}\nlocation @kyc_unauth'), /traceId/);
  const apiTrace = '  proxy_set_header X-Trace-Id $request_id;\n  error_page 413 = @too_large;\n';
  assert.match(site(apiTrace, '  error_page 413 = @too_large;\n'), /location \/api\/.*X-Trace-Id/);
});
