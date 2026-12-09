// scripts/scrub-traces.sh 的测试：含令牌的文件（包括 zip 里压缩过的）删掉，别的留下；没有令牌时 trace 一律删掉（PR #8 运维安全 🟡1）
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync, execFileSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, existsSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), 'scrub-traces.sh');
const TOKEN = 'tok' + 'e2e'.repeat(10);

function fixture() {
  const dir = mkdtempSync(join(tmpdir(), 'scrub-'));
  mkdirSync(join(dir, 'smoke-a'));
  mkdirSync(join(dir, 'login-b'));
  // trace.zip 里的网络记录是压缩过的：直接按字节找找不到，要解开
  const zip = (path, text) => execFileSync('python3', ['-c', 'import sys, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED) as z: z.writestr("trace.network", sys.argv[2] * 20)', path, text]);
  zip(join(dir, 'smoke-a', 'trace.zip'), `{"name":"X-Crm-Test-Admin","value":"${TOKEN}"}`);
  zip(join(dir, 'login-b', 'trace.zip'), '{"name":"accept","value":"*/*"}');
  writeFileSync(join(dir, 'smoke-a', 'error-context.md'), `header ${TOKEN}`);
  writeFileSync(join(dir, 'login-b', 'test-failed-1.png'), 'png');
  return dir;
}

test('含测试管理员令牌的 trace 和文件删掉，别的留下；输出不打印令牌', () => {
  const dir = fixture();
  const r = spawnSync(SCRIPT, [dir], { env: { ...process.env, CRM_E2E_TEST_ADMIN_TOKEN: TOKEN }, encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  assert.equal(existsSync(join(dir, 'smoke-a', 'trace.zip')), false);
  assert.equal(existsSync(join(dir, 'smoke-a', 'error-context.md')), false);
  assert.equal(existsSync(join(dir, 'login-b', 'trace.zip')), true);
  assert.equal(existsSync(join(dir, 'login-b', 'test-failed-1.png')), true);
  assert.ok(!r.stdout.includes(TOKEN));
  assert.match(r.stdout, /删掉含测试管理员令牌的文件/);
});

test('没有令牌（分不清）→ trace 一律删掉；目录不存在 → 什么都不做', () => {
  const dir = fixture();
  const r = spawnSync(SCRIPT, [dir], { env: { ...process.env, CRM_E2E_TEST_ADMIN_TOKEN: '' }, encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  assert.equal(existsSync(join(dir, 'smoke-a', 'trace.zip')), false);
  assert.equal(existsSync(join(dir, 'login-b', 'trace.zip')), false);
  assert.equal(existsSync(join(dir, 'login-b', 'test-failed-1.png')), true);
  assert.equal(spawnSync(SCRIPT, [join(dir, 'nope')], { encoding: 'utf8' }).status, 0);
});
