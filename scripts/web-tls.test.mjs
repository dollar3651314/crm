// web/tls.sh 的测试（第 1 批 C 第 2a 步）：没有域名只听 80；有域名没证书 80 只回答验证、别的 503；有证书 80 跳 https、443 只认这个域名、HSTS 不带子域名。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), '..', 'web', 'tls.sh');

function run(domain, { cert = false } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'webtls-'));
  const conf = join(dir, 'default.conf');
  if (cert) {
    writeFileSync(join(dir, 'fullchain.pem'), 'CERT\n');
    writeFileSync(join(dir, 'privkey.pem'), 'KEY\n');
  }
  const r = spawnSync('sh', [SCRIPT], { env: { PATH: process.env.PATH, CRM_DOMAIN: domain, CRM_NGINX_CONF: conf, CRM_TLS_DIR: dir }, encoding: 'utf8' });
  let text = '';
  try {
    text = readFileSync(conf, 'utf8');
  } catch {
    // 拒绝时不写
  }
  return { status: r.status, out: r.stdout, err: r.stderr, conf: text, dir };
}

test('没有 CRM_DOMAIN（本机、CI、SSH 隧道）：只听 80，直接给站点内容，没有 443、没有跳转', () => {
  const r = run('');
  assert.equal(r.status, 0, r.err);
  assert.match(r.conf, /listen 80;/);
  assert.match(r.conf, /include \/etc\/nginx\/crm-site\.conf;/);
  assert.doesNotMatch(r.conf, /443|return 301|Strict-Transport-Security/);
});

test('有域名、还没有证书：80 只回答 Let\'s Encrypt 的验证，别的回 503（不在公网上用明文收密码），不 include 站点内容', () => {
  const r = run('crm.quickcome.online');
  assert.equal(r.status, 0, r.err);
  assert.match(r.conf, /location \/\.well-known\/acme-challenge\/ \{\n\s+root \/var\/www\/certbot;/);
  assert.match(r.conf, /return 503/);
  assert.doesNotMatch(r.conf, /crm-site\.conf|443/);
});

test('有域名、有证书：80 跳到写死的 https://<域名>（不用请求里的 Host）；443 默认拒绝握手、只认这个域名；HSTS 不带 includeSubDomains / preload', () => {
  const r = run('crm.quickcome.online', { cert: true });
  assert.equal(r.status, 0, r.err);
  assert.match(r.conf, /return 301 https:\/\/crm\.quickcome\.online\$request_uri;/);
  assert.doesNotMatch(r.conf, /\$host|\$http_host/);
  assert.match(r.conf, /listen 443 ssl default_server;\n\s+ssl_reject_handshake on;/);
  assert.match(r.conf, /server_name crm\.quickcome\.online;/);
  assert.match(r.conf, new RegExp(`ssl_certificate ${r.dir}/fullchain\\.pem;`));
  assert.match(r.conf, /add_header Strict-Transport-Security "max-age=3600" always;/);
  assert.doesNotMatch(r.conf, /includeSubDomains|preload/);
  assert.match(r.conf, /ssl_protocols TLSv1\.2 TLSv1\.3;/);
  // 站点内容只在 443 那个 server 里
  assert.equal(r.conf.match(/include \/etc\/nginx\/crm-site\.conf;/g).length, 1);
  assert.match(r.conf, /location \/\.well-known\/acme-challenge\//, '续期时 80 还要能回答验证');
});

test('域名写错就不启动（会被拼进 Nginx 配置）', () => {
  for (const d of ['crm', 'CRM.quickcome.online', 'crm..quickcome.online', '.crm.quickcome.online', 'crm.quickcome.online.', '-crm.quickcome.online', 'crm-.quickcome.online', 'crm.quickcome.online; return 200', 'crm.quickcome.online$x']) {
    const r = run(d, { cert: true });
    assert.equal(r.status, 1, d);
    assert.match(r.err, /CRM_DOMAIN/, d);
    assert.equal(r.conf, '', d);
  }
});
