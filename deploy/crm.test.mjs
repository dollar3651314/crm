// deploy/crm 最小版的测试（node --test deploy/crm.test.mjs）：在临时目录里演练和真装，不碰 /opt、不碰 Docker 配置。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, statSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const CRM = join(dirname(fileURLToPath(import.meta.url)), 'crm');

test('演练：已有 Docker 时不写 daemon.json、不重启 Docker，名字都是 crm- 开头', () => {
  const home = mkdtempSync(join(tmpdir(), 'crm-home-'));
  const out = execFileSync(CRM, ['install', '--dry-run'], { env: { ...process.env, CRM_HOME: home, CRM_SYSTEMD_DIR: home }, encoding: 'utf8' });
  assert.doesNotMatch(out, /daemon\.json\s*$/m);
  assert.doesNotMatch(out, /systemctl restart docker/);
  assert.match(out, /crm-deploy\.timer/);
  assert.doesNotMatch(out, /\/opt\/trading|\/opt\/topup/);
  assert.equal(existsSync(join(home, '.env')), false, '演练不写文件');
});

test('真装到临时目录：.env 是 600、外部密钥留空，定时器文件写在 crm- 名下', (t) => {
  if (process.getuid && process.getuid() !== 0) {
    // 非 root 时 install 会按设计拒绝；这里改测拒绝本身
    const r = spawnSync(CRM, ['install'], { env: { ...process.env, CRM_HOME: '/tmp/x', CRM_SYSTEMD_DIR: '/tmp/x' }, encoding: 'utf8' });
    assert.equal(r.status, 2);
    assert.match(r.stdout, /root/);
    return;
  }
  const home = mkdtempSync(join(tmpdir(), 'crm-home-'));
  execFileSync(CRM, ['install'], { env: { ...process.env, CRM_HOME: home, CRM_SYSTEMD_DIR: home }, encoding: 'utf8' });
  const env = readFileSync(join(home, '.env'), 'utf8');
  assert.match(env, /^MT5_MANAGER_PASSWORD=$/m);
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
  assert.ok(existsSync(join(home, 'crm-deploy.timer')));
  assert.match(readFileSync(join(home, 'crm-deploy.service'), 'utf8'), /docker compose -p crm /);
  t.diagnostic('installed into ' + home);
});

test('不能装进别的项目的目录', () => {
  const r = spawnSync(CRM, ['install', '--dry-run'], { env: { ...process.env, CRM_HOME: '/opt/trading' }, encoding: 'utf8' });
  assert.equal(r.status, 2);
  assert.match(r.stdout, /别的项目/);
});
