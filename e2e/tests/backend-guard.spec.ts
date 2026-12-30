import { expect, test } from '../support/fixtures';
import { assertLocalDocker, containerState, dockerEndpointRefusal, localStackRefusal, redisCli, resetRateLimits, serverProjectRefusal, sql } from '../support/backend';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

// D4-3 第 2 轮 🟢5：e2e 进容器改库前的保护。默认 compose 项目名 crm 和测试服一样，指到别的地址或没显式设项目名时，
// sql / ops / resetRateLimits 一律拒绝（报的是保护的原因，不是 docker 的错）。都不连浏览器、不改库。各条调不调 docker、连不连整套（PR #29 第 2 轮 🟢7 写清）：
//   - 地址、项目名、标签、docker 地址的判断：纯函数，不调 docker；
//   - DOCKER_HOST / docker context 指向远程：拒绝发生在调 docker ps 之前；只在临时 DOCKER_CONFIG 里用本机 docker 命令建、选 context（只写那个临时目录，不连远程）；
//   - 最后一条"保护恢复后照常能用"：连本机整套跑一次 SELECT 1（只读），所以要整套起着。

const LOCAL = { CRM_E2E_COMPOSE_PROJECT: 'crm' };

test('改库保护：本机地址 + 显式项目名才放行；测试服地址、非法地址、没设项目名都拒绝', () => {
  expect(localStackRefusal({ ...LOCAL })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://127.0.0.1:8081' })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://localhost:18081' })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://[::1]:8081' })).toBeNull();
  // 测试服（域名、公网 IP）、长得像本机的域名
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'https://crm-staging.example.test' })).toMatch(/主机是 crm-staging\.example\.test/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://203.0.113.10:8081' })).toMatch(/主机是 203\.0\.113\.10/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'http://127.0.0.1.example.test' })).toMatch(/主机是 127\.0\.0\.1\.example\.test/);
  expect(localStackRefusal({ ...LOCAL, CRM_E2E_BASE_URL: 'not a url' })).toMatch(/不是合法地址/);
  // 没显式设项目名（空串也算没设），哪怕地址是本机
  expect(localStackRefusal({})).toMatch(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
  expect(localStackRefusal({ CRM_E2E_COMPOSE_PROJECT: '' })).toMatch(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
  // PR #28 复审：报错不再教人"设成 crm"（那是服务器上的项目名）
  expect(localStackRefusal({})).not.toMatch(/设成 crm/);
});

test('改库保护（PR #28 复审）：DOCKER_HOST 指向远程（tcp、ssh，含指向 127.0.0.1 的 tcp 隧道）拒绝；本机 unix 套接字放行', () => {
  expect(localStackRefusal({ ...LOCAL, DOCKER_HOST: 'unix:///var/run/docker.sock' })).toBeNull();
  expect(localStackRefusal({ ...LOCAL, DOCKER_HOST: 'unix:///run/user/1000/docker.sock' })).toBeNull();
  for (const h of ['ssh://deploy@203.0.113.10', 'tcp://203.0.113.10:2376', 'tcp://127.0.0.1:2375', 'tcp://localhost:2375', 'http://127.0.0.1:2375', 'unix://', 'fd://']) {
    expect(localStackRefusal({ ...LOCAL, DOCKER_HOST: h }), h).toMatch(/拒绝进容器改库：docker 连的是 .*只允许本机的 unix:\/\/ 套接字（来自环境变量 DOCKER_HOST）/);
  }
  expect(dockerEndpointRefusal('unix:///var/run/docker.sock')).toBeNull();
  expect(dockerEndpointRefusal('npipe:////./pipe/docker_engine')).toBeNull();
  expect(dockerEndpointRefusal('')).toMatch(/docker 连的是 （空）/);
  expect(dockerEndpointRefusal('ssh://u@crm.example.test')).toMatch(/docker 连的是 ssh:\/\/u@crm\.example\.test/);
});

test('改库保护（PR #28 复审）：项目名是 crm 时，容器标签里的 compose 文件必须有 compose.build.yml；别的项目名不查这一条', () => {
  const lbl = (files: string) => ({ 'com.docker.compose.project': 'crm', 'com.docker.compose.project.config_files': files });
  // CI、本机按项目地图起的整套
  expect(serverProjectRefusal('crm', lbl('/home/runner/work/crm/crm/deploy/compose.yml,/home/runner/work/crm/crm/deploy/compose.build.yml'))).toBeNull();
  expect(serverProjectRefusal('crm', lbl('C:\\src\\crm\\deploy\\compose.yml,C:\\src\\crm\\deploy\\compose.build.yml'))).toBeNull();
  // 服务器上的样子（只有 compose.yml，或再叠 compose.public.yml）、名字像但不是、没有标签
  for (const files of ['/opt/crm/compose.yml', '/opt/crm/compose.yml,/opt/crm/compose.public.yml', '/opt/crm/compose.yml,/opt/crm/compose.build.yml.bak', '/opt/crm/xcompose.build.yml', '']) {
    expect(serverProjectRefusal('crm', lbl(files)), files).toMatch(/项目名 crm 和服务器上的一样，而这个容器不是用 deploy\/compose\.build\.yml 起的/);
  }
  expect(serverProjectRefusal('crm', {})).toMatch(/不是用 deploy\/compose\.build\.yml 起的/);
  expect(serverProjectRefusal('crm', null)).toMatch(/不是用 deploy\/compose\.build\.yml 起的/);
  expect(serverProjectRefusal('crm', lbl('/opt/crm/compose.yml'))).not.toMatch(/设成 crm/);
  // 别的项目名（本机自己起的）不查标签
  expect(serverProjectRefusal('crm-mine', lbl('/opt/crm/compose.yml'))).toBeNull();
});

test('改库保护：拒绝时 sql、resetRateLimits 直接抛保护的原因，不调 docker', () => {
  const saved = { base: process.env.CRM_E2E_BASE_URL, project: process.env.CRM_E2E_COMPOSE_PROJECT };
  const restore = () => {
    for (const [k, v] of [['CRM_E2E_BASE_URL', saved.base], ['CRM_E2E_COMPOSE_PROJECT', saved.project]] as const) {
      if (v === undefined) delete process.env[k];
      else process.env[k] = v;
    }
  };
  try {
    process.env.CRM_E2E_BASE_URL = 'https://crm-staging.example.test';
    process.env.CRM_E2E_COMPOSE_PROJECT = 'crm';
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/拒绝进容器改库：CRM_E2E_BASE_URL 的主机是 crm-staging\.example\.test/);
    expect(() => resetRateLimits()).toThrow(/拒绝进容器改库/);
    expect(() => assertLocalDocker()).toThrow(/拒绝进容器改库/);
    process.env.CRM_E2E_BASE_URL = 'http://127.0.0.1:8081';
    delete process.env.CRM_E2E_COMPOSE_PROJECT;
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/没有显式设 CRM_E2E_COMPOSE_PROJECT/);
  } finally {
    restore();
  }
});

test('改库保护（PR #28 复审）：DOCKER_HOST 或 docker context 指向远程时，sql、resetRateLimits 拒绝（docker context 只在本机读配置，不连远程）', () => {
  const keys = ['DOCKER_HOST', 'DOCKER_CONTEXT', 'DOCKER_CONFIG'] as const;
  const saved = Object.fromEntries(keys.map((k) => [k, process.env[k]]));
  // 临时的 docker 配置目录：建一个指向远程的 context，不碰本机真正的 ~/.docker
  const cfg = mkdtempSync(join(tmpdir(), 'crm-e2e-docker-'));
  try {
    process.env.DOCKER_HOST = 'ssh://deploy@203.0.113.10';
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/docker 连的是 ssh:\/\/deploy@203\.0\.113\.10.*（来自环境变量 DOCKER_HOST）/);
    delete process.env.DOCKER_HOST;
    execFileSync('docker', ['context', 'create', 'crm-e2e-remote', '--docker', 'host=ssh://deploy@203.0.113.10'], { env: { ...process.env, DOCKER_CONFIG: cfg }, stdio: 'ignore' });
    process.env.DOCKER_CONFIG = cfg;
    process.env.DOCKER_CONTEXT = 'crm-e2e-remote';
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/docker 连的是 ssh:\/\/deploy@203\.0\.113\.10.*（docker context：crm-e2e-remote）/);
    expect(() => resetRateLimits()).toThrow(/docker 连的是 ssh:/);
    expect(() => assertLocalDocker()).toThrow(/docker 连的是 ssh:/); // crm-e2e-redis137#4：用例直接调 docker 前的同一道保护
    // 没设 DOCKER_CONTEXT、用 docker context use 选中的也一样
    delete process.env.DOCKER_CONTEXT;
    execFileSync('docker', ['context', 'use', 'crm-e2e-remote'], { env: { ...process.env, DOCKER_CONFIG: cfg }, stdio: 'ignore' });
    expect(() => sql('DELETE FROM alert_recipient;')).toThrow(/docker 连的是 ssh:.*（docker context：当前选中的）/);
  } finally {
    for (const k of keys) {
      if (saved[k] === undefined) delete process.env[k];
      else process.env[k] = saved[k];
    }
    rmSync(cfg, { recursive: true, force: true });
  }
});

test('改库保护：上一条改过的 DOCKER_HOST / DOCKER_CONTEXT / DOCKER_CONFIG 恢复后，本机整套照常能用（连整套、只读 SELECT 1）', () => {
  expect(sql('SELECT 1;')).toBe('1');
});

test('crm-e2e-redis137#2：resetRateLimits 一次清完 rl:* vc:* lg:* promo:* 四个前缀、别的键不动；不 exec 进 redis 容器（一次性容器跑 redis-cli）', () => {
  const tag = `${Date.now()}`;
  const keys = ['rl:', 'vc:', 'lg:', 'promo:'].map((p) => `${p}e2e-reset:${tag}`);
  const keep = `keep:e2e-reset:${tag}`;
  try {
    for (const k of [...keys, keep]) expect(redisCli(['SET', k, '1', 'EX', '120']).stdout.trim()).toBe('OK');
    const before = containerState('redis');
    resetRateLimits();
    for (const k of keys) expect(redisCli(['EXISTS', k]).stdout.trim(), k).toBe('0');
    expect(redisCli(['EXISTS', keep]).stdout.trim()).toBe('1');
    // 清理不在 redis 容器里起进程（redisCli 在同一网络上起一次性容器）：redis 容器没因为这次清理重启
    const after = containerState('redis');
    expect(after.restarts).toBe(before.restarts);
    expect(after.running).toBe(true);
  } finally {
    redisCli(['DEL', keep, ...keys]);
  }
});


test('crm-e2e-redis137#3（#241 审查 🟡1）：redis 回错误（redis-cli 退出码仍是 0）时 resetRateLimits 要抛错——另起一个禁用了 EVAL 的 redis 当"整套的 redis"，不碰真整套', () => {
  // 用真整套 redis 容器的同一个镜像（按镜像 ID），起一个带 compose 标签的 redis（项目名是一次性的，不是 crm），启动时把 EVAL 改名禁用：
  // 它对 EVAL 回 "ERR unknown command"，redis-cli 退出码 0。只把 CRM_E2E_COMPOSE_PROJECT 临时指向它，用完删容器（连匿名卷）、还原变量
  // #244 审查 🟡2：下面几步直接调 docker（docker ps / inspect / run / rm），先过同一道改库保护，远程 docker 一条都不发
  assertLocalDocker();
  const project = `crm-e2e-rediserr-${Date.now()}`;
  const realId = execFileSync('docker', ['ps', '-q', '-f', `label=com.docker.compose.project=${process.env.CRM_E2E_COMPOSE_PROJECT}`, '-f', 'label=com.docker.compose.service=redis'],
    { encoding: 'utf8' }).trim().split('\n')[0];
  expect(realId, '整套的 redis 在跑').toBeTruthy();
  const image = execFileSync('docker', ['inspect', '--format', '{{.Image}}', realId], { encoding: 'utf8' }).trim();
  const fake = execFileSync('docker', ['run', '-d', '--pull', 'never', '--memory', '32m', '--label', `com.docker.compose.project=${project}`, '--label', 'com.docker.compose.service=redis',
    image, 'redis-server', '--save', '', '--appendonly', 'no', '--rename-command', 'EVAL', ''], { encoding: 'utf8' }).trim();
  const saved = process.env.CRM_E2E_COMPOSE_PROJECT;
  try {
    process.env.CRM_E2E_COMPOSE_PROJECT = project;
    let pong = '';
    for (let i = 0; i < 50 && pong !== 'PONG'; i++) pong = redisCli(['PING']).stdout.trim();
    expect(pong).toBe('PONG');
    const raw = redisCli(['EVAL', 'return 1', '0']);
    expect(raw.status, '前提：redis-cli 遇到错误回复退出码是 0').toBe(0);
    expect(raw.stdout).toMatch(/ERR unknown command/);
    expect(() => resetRateLimits()).toThrow(/resetRateLimits 清 .*失败[\s\S]*ERR unknown command/);
  } finally {
    process.env.CRM_E2E_COMPOSE_PROJECT = saved;
    execFileSync('docker', ['rm', '-f', '-v', fake], { stdio: 'ignore' }); // -v：连 redis 镜像自带的 /data 匿名卷一起删（#244 审查 🟡1）
  }
});
