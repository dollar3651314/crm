// scripts/scan-log-leaks.mjs 的测试（node --test scripts/）。密钥都是这里现生成的随机值，不是真密钥。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync, readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { randomBytes } from 'node:crypto';
import { run, secretForms, scanText } from './scan-log-leaks.mjs';

const b64 = () => randomBytes(32).toString('base64');
const hex = () => randomBytes(16).toString('hex');
const DOC = ['--doc', 'e2e=\\bE2E[0-9A-F]{12}\\b', '--doc', '样例=\\bE[0-9]{8}\\b'];

function withLog(content, fn) {
  const dir = mkdtempSync(join(tmpdir(), 'log-leaks-'));
  try {
    const f = join(dir, 'a.log');
    writeFileSync(f, content);
    return fn(f, dir);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

test('正例：日志里只有打码的证件号、密钥的变量名、别的随机串 → 通过', () => {
  const env = { K: b64(), P: hex() };
  const log = ['INFO 证件号 E2E********12 已加密', 'CRM_DOC_KEYS=*** P=***', `trace ${hex()}`, 'E1234567 只有 7 位'].join('\n');
  withLog(log, (f) => assert.deepEqual(run(['--env', 'K,P', ...DOC, f], env), []));
});

test('密钥原样出现、证件号原样出现 → 报位置，不打印值', () => {
  const env = { P: hex() };
  withLog(`a\nconnect password=${env.P}\nKYC 提交 E2E0123456789AB\nE12345678`, (f) => {
    const p = run(['--env', 'P', ...DOC, f], env);
    assert.deepEqual(p.map((x) => x.replace(f, 'F')), ['F:2 出现了密钥 P', 'F:3 出现了证件号 e2e', 'F:4 出现了证件号 样例']);
    assert.ok(p.every((x) => !x.includes(env.P) && !x.includes('E2E0123456789AB')));
  });
});

test('绕过：Base64 密钥去掉结尾 =、URL 编码后出现也算', () => {
  let k = b64();
  while (!/[+/]/.test(k)) k = b64();
  const env = { K: k };
  assert.ok(k.endsWith('='));
  withLog(`x ${k.replace(/=+$/, '')} y`, (f) => assert.equal(run(['--env', 'K', f], env).length, 1));
  withLog(`url?key=${encodeURIComponent(k)}`, (f) => assert.equal(run(['--env', 'K', f], env).length, 1));
});

test('绕过：多把密钥（v1:…,v2:…）只扫第一把——第二把出现也要报，并去掉版本号前缀', () => {
  const k1 = b64(), k2 = b64();
  const forms = secretForms('CRM_DOC_KEYS', `v1:${k1},v2:${k2}`);
  assert.ok(forms.some((x) => x.text === k2 && x.label === 'CRM_DOC_KEYS 第 2 把'));
  assert.ok(forms.every((x) => !x.text.startsWith('v1:')));
  assert.deepEqual(scanText(`z ${k2}`, forms, []), [{ line: 1, what: '密钥 CRM_DOC_KEYS 第 2 把' }]);
});

test('绕过：证件号写成小写也算', () => {
  withLog('kyc e2e0123456789ab done', (f) => assert.equal(run([...DOC, f], {}).length, 1));
});

test('--doc-case 分大小写：大写的证件号报，同样子的小写十六进制（UUID 最后一段）不报', () => {
  const D = ['--doc-case', 'e2e=(?<![-\\w])F[23][0-9A-F]{10}\\b'];
  withLog('req 9f1c2d3e-aaaa-bbbb-cccc-f3a1b2c3d4e5 ok', (f) => assert.deepEqual(run([...D, f], {}), []));
  withLog('kyc F3A1B2C3D4E5 ok', (f) => assert.equal(run([...D, f], {}).length, 1));
});

test('绕过：给了变量名但值是空的、太短的 → 报错（不当成"没搜到"）', () => {
  withLog('x', (f) => {
    assert.throws(() => run(['--env', 'NOPE', f], {}), /NOPE 没有值/);
    assert.throws(() => run(['--env', 'S', f], { S: 'short' }), /短于 12/);
    assert.throws(() => run(['--env', 'S', f], { S: `v1:${b64()},v2:abc` }), /第 2 把只有 3 个字符/);
  });
});

test('绕过：日志文件不存在、是空的、没给日志 → 不算通过', () => {
  const env = { P: hex() };
  withLog('', (f, dir) => {
    assert.deepEqual(run(['--env', 'P', f], env).map((x) => x.replace(f, 'F')), ['F：日志文件是空的']);
    assert.match(run(['--env', 'P', join(dir, 'missing.log')], env)[0], /日志文件不存在/);
  });
  assert.throws(() => run(['--env', 'P'], env), /没给日志文件/);
  assert.throws(() => run(['x.log'], env), /至少给一个/);
});

test('直接执行时路径带空格也认得出是入口（#175 审查：原来静默 0 退出）：日志文件不存在 → 退出码 1', () => {
  const dir = mkdtempSync(join(tmpdir(), 'log leaks 带 空格-'));
  try {
    const script = join(dir, 'scan-log-leaks.mjs');
    writeFileSync(script, readFileSync(fileURLToPath(new URL('./scan-log-leaks.mjs', import.meta.url))));
    const r = spawnSync(process.execPath, [script, '--doc', 'x=E[0-9]{8}', join(dir, 'nope.log')], { encoding: 'utf8' });
    assert.equal(r.status, 1);
    assert.match(r.stdout, /日志文件不存在/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
