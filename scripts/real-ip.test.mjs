// web/real-ip.sh 的测试（PR #8 运维安全复审 🟡2）：空 = 不认任何 X-Forwarded-For；/0 和太宽的网段拒绝启动，偏宽的警告；写错的拒绝。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), '..', 'web', 'real-ip.sh');

function run(from) {
  const conf = join(mkdtempSync(join(tmpdir(), 'realip-')), '00-real-ip.conf');
  const r = spawnSync('sh', [SCRIPT], { env: { PATH: process.env.PATH, CRM_REAL_IP_FROM: from, CRM_REAL_IP_CONF: conf }, encoding: 'utf8' });
  return { status: r.status, err: r.stderr, conf: readFileSync(conf, 'utf8') };
}

test('空：不认任何 X-Forwarded-For（配置文件是空的）', () => {
  const r = run('');
  assert.equal(r.status, 0);
  assert.equal(r.conf, '');
});

test('确切地址和 /24、/64 以内的网段照常写', () => {
  const r = run('172.31.250.1, 10.0.0.0/24,2001:db8::/64');
  assert.equal(r.status, 0, r.err);
  assert.equal(r.err, '');
  assert.match(r.conf, /set_real_ip_from 172\.31\.250\.1;\nset_real_ip_from 10\.0\.0\.0\/24;\nset_real_ip_from 2001:db8::\/64;\nreal_ip_header X-Forwarded-For;\nreal_ip_recursive on;/);
});

for (const bad of ['0.0.0.0/0', '::/0', '10.0.0.0/8', '172.16.0.0/12', '2001:db8::/32', '2001::/47']) {
  test(`太宽拒绝启动：${bad}`, () => {
    const r = run(`172.31.250.1,${bad}`);
    assert.equal(r.status, 1);
    assert.match(r.err, /太宽/);
  });
}

for (const wide of ['10.1.0.0/16', '10.1.0.0/20', '2001:db8:1::/48', '2001:db8:1::/56']) {
  test(`偏宽只警告：${wide}`, () => {
    const r = run(wide);
    assert.equal(r.status, 0, r.err);
    assert.match(r.err, /警告/);
    assert.match(r.conf, new RegExp(`set_real_ip_from ${wide.replace(/[./]/g, '\\$&')};`));
  });
}

for (const junk of ['example.com', '10.0.0.1/', '10.0.0.0/33', '::/129', '1.2.3.4/2/3', '/24', '1.2.3.4;deny']) {
  test(`写错拒绝启动：${junk}`, () => {
    assert.equal(run(junk).status, 1);
  });
}
