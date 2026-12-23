// scripts/ci-web-ports.sh 的测试（crm-ci-443#1）：runner 上 80 / 443 被占时主流程改用空闲高端口，只改 CI 机器上装好的那一份。
// 用假的 ss / sudo / docker（放在 PATH 最前面）模拟"谁在听"；patch 用仓库里真的 deploy/compose.public.yml、deploy/crm 的副本，
// 改完再 source 改过的 crm，调它自己的 port_holders，核对查的是新端口（高端口被占报出来、443 被占不再挡）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, readFileSync, copyFileSync, chmodSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const SCRIPT = join(ROOT, 'scripts', 'ci-web-ports.sh');

// 假命令：BUSY 里列的端口"有人在听"（outbound-proxy 占着），别的没人
function fakeBin() {
  const bin = mkdtempSync(join(tmpdir(), 'ci443-bin-'));
  const ss = `#!/usr/bin/env bash
port=$(printf '%s' "$*" | grep -o 'sport = :[0-9]*' | grep -o '[0-9]*$')
for b in $BUSY; do
  if [ "$b" = "$port" ]; then echo "LISTEN 0 4096 0.0.0.0:$port 0.0.0.0:* users:((\\"outbound-proxy\\",pid=2102,fd=4))"; fi
done
`;
  writeFileSync(join(bin, 'ss'), ss);
  writeFileSync(join(bin, 'sudo'), '#!/usr/bin/env bash\n[ "$1" = -n ] && shift\nexec "$@"\n');
  writeFileSync(join(bin, 'docker'), '#!/usr/bin/env bash\nexit 0\n');
  for (const f of ['ss', 'sudo', 'docker']) chmodSync(join(bin, f), 0o755);
  return bin;
}

function run(args, busy, extraEnv = {}) {
  const bin = fakeBin();
  return spawnSync(SCRIPT, args, { encoding: 'utf8', env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, BUSY: busy, ...extraEnv } });
}

test('80、443 都空着 → 照旧 80 443，不打诊断', () => {
  const r = run(['pick'], '');
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), '80 443');
  assert.equal(r.stderr, '');
});

test('443 被 outbound-proxy 占着 → 挑空闲高端口对，诊断里有占用的进程', () => {
  const r = run(['pick'], '443');
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), '28080 28443');
  assert.match(r.stderr, /端口 443 被占/);
  assert.match(r.stderr, /outbound-proxy/);
});

test('第一对高端口也被占 → 跳到下一对', () => {
  const r = run(['pick'], '80 28443');
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), '28180 28543');
});

function installed() {
  const home = mkdtempSync(join(tmpdir(), 'ci443-home-'));
  copyFileSync(join(ROOT, 'deploy', 'compose.public.yml'), join(home, 'compose.public.yml'));
  copyFileSync(join(ROOT, 'deploy', 'crm'), join(home, 'crm'));
  return home;
}

test('patch：只改装好的那一份；compose 映射和 port_holders 都换成新端口；仓库里的模板不动', () => {
  const home = installed();
  const before = readFileSync(join(ROOT, 'deploy', 'crm'), 'utf8');
  const r = run(['patch', home, '28080', '28443'], '');
  assert.equal(r.status, 0, r.stderr);
  const pub = readFileSync(join(home, 'compose.public.yml'), 'utf8');
  assert.match(pub, /"127\.0\.0\.1:28080:80"/);
  assert.match(pub, /"127\.0\.0\.1:28443:443"/);
  assert.doesNotMatch(pub, /0\.0\.0\.0:284/, '高端口不对外（B8-5 端口核对只许 web 的 80、443 对外）');
  assert.doesNotMatch(pub, /"0\.0\.0\.0:(80:80|443:443)"/);
  const crm = readFileSync(join(home, 'crm'), 'utf8');
  assert.match(crm, / {2}for p in 28080 28443; do/);
  assert.ok(crm.includes('/:(28080|28443)->/'));
  assert.equal(readFileSync(join(ROOT, 'deploy', 'crm'), 'utf8'), before, '仓库里的 deploy/crm 不能动');
  assert.match(readFileSync(join(ROOT, 'deploy', 'compose.public.yml'), 'utf8'), /"0\.0\.0\.0:443:443"/);

  // 改过的 crm 自己的 port_holders：443 被占不再挡；新端口被占照样报出来（生产的"不替别人停"在 CI 端口上照旧生效）
  const bin = fakeBin();
  const holders = (busy) => spawnSync('bash', ['-c', 'source "$1"; port_holders', '_', join(home, 'crm')],
    { encoding: 'utf8', env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, BUSY: busy } });
  assert.equal(holders('443').stdout.trim(), '');
  assert.match(holders('28443').stdout, /端口 28443 进程/);
});

test('patch "80 443" → 什么都不改；模板对不上（同一行出现两次）→ 失败、不改', () => {
  const home = installed();
  const r = run(['patch', home, '80', '443'], '');
  assert.equal(r.status, 0, r.stderr);
  assert.equal(readFileSync(join(home, 'crm'), 'utf8'), readFileSync(join(ROOT, 'deploy', 'crm'), 'utf8'));

  const pub = join(home, 'compose.public.yml');
  writeFileSync(pub, readFileSync(pub, 'utf8') + '\n# "0.0.0.0:80:80"\n');
  const r2 = run(['patch', home, '28080', '28443'], '');
  assert.notEqual(r2.status, 0);
  assert.match(r2.stderr, /出现 2 次/);
  assert.match(readFileSync(pub, 'utf8'), /- "0\.0\.0\.0:80:80"/);
});

test('参数不对 → 退出码 2', () => {
  assert.equal(run([], '').status, 2);
  assert.equal(run(['patch', '/nonexistent'], '').status, 2);
});
