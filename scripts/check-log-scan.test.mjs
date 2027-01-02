// scripts/check-log-scan.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { parse, stringify } from 'yaml';
import { problems, commands, recreates } from './check-log-scan.mjs';

const REAL = readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8');

/** 真 ci.yml 里，在 job 的日志扫描那一步前面插一步（run 给定）；scanRun 给了就换掉扫描那一步的 run */
function withStep(job, run, scanRun) {
  const doc = parse(REAL);
  const steps = doc.jobs[job].steps;
  const i = steps.findIndex((s) => String(s.name ?? '').includes('整套日志里没有'));
  assert.ok(i > 0, `${job} 里找得到扫描那一步`);
  if (scanRun !== undefined) steps[i].run = scanRun;
  steps.splice(i, 0, { name: '插进来的一步', run });
  return stringify(doc);
}

test('真 ci.yml：e2e、e2e-demo 扫描整套日志之前都没有重建容器', () => {
  assert.deepEqual(problems(REAL), []);
});

test('绕过：#353 第一版那一步（换环境变量 docker compose up --no-build crm-app）在 e2e-demo 扫描之前 → 报', () => {
  const bad = withStep('e2e-demo', [
    'echo CRM_KYC_UPLOAD_MAX_SECONDS=90 >> "$RUNNER_TEMP/crm-stack.env"',
    '(cd .. && env -u CRM_DB_PASSWORD \\',
    '  docker compose -p crm --env-file "$RUNNER_TEMP/crm-stack.env" -f deploy/compose.yml up -d --no-build --wait crm-app)',
  ].join('\n'));
  const p = problems(bad);
  assert.equal(p.length, 1, p.join('\n'));
  assert.match(p[0], /e2e-demo：.*插进来的一步.*重建/);
});

test('绕过：各种写法的重建 / 删容器（续行、&&、;、|、子 shell、docker-compose、--force-recreate、down、rm、docker rm、docker container rm）在 e2e 扫描之前 → 都报', () => {
  const runs = [
    'docker \\\n  compose -p crm up -d crm-app',
    'true && docker compose -p crm up -d --force-recreate',
    'echo x; docker compose -p crm down',
    'echo x | docker compose rm -f crm-app',
    '( docker-compose -p crm up -d )',
    'docker rm -f crm-crm-app-1',
    'docker container rm crm-crm-app-1',
    'docker compose -p crm create crm-app',
  ];
  for (const r of runs) assert.equal(problems(withStep('e2e', r)).length, 1, `没拦住：${r}`);
});

test('绕过：扫描那一步改了名字（找不到"整套日志里没有"）→ 报，不当成"没有扫描就没有问题"', () => {
  const doc = parse(REAL);
  for (const s of doc.jobs['e2e-demo'].steps) if (String(s.name ?? '').includes('整套日志里没有')) s.name = '扫一下日志';
  assert.match(problems(stringify(doc)).join('\n'), /e2e-demo：找不到"整套日志里没有……"那一步/);
});

test('绕过：重建前存了日志、但扫描那一步不扫这个文件 → 照样报；扫了才放行', () => {
  const run = 'for c in $(docker ps -aq); do docker logs "$c" >> "$RUNNER_TEMP/before.log" 2>&1; done\ndocker compose -p crm up -d crm-app';
  assert.equal(problems(withStep('e2e-demo', run)).length, 1, '扫描没扫 before.log');
  const scan = 'cat "$RUNNER_TEMP/before.log" > "$RUNNER_TEMP/stack.log"\nfor c in $(docker ps -aq); do docker logs "$c"; done >> "$RUNNER_TEMP/stack.log"';
  assert.deepEqual(problems(withStep('e2e-demo', run, scan)), []);
});

test('不报：docker restart / stop（容器还在、日志还在）、带 --no-recreate 的 up、扫描之后的重建', () => {
  assert.deepEqual(problems(withStep('e2e-demo', 'docker restart crm-mt5-sim-1\ndocker stop crm-mt5-sim-1 && docker start crm-mt5-sim-1')), []);
  assert.deepEqual(problems(withStep('e2e', 'docker compose -p crm up -d --no-recreate crm-app')), []);
  const doc = parse(REAL);
  doc.jobs.e2e.steps.push({ name: '扫描之后', run: 'docker compose -p crm down' });
  assert.deepEqual(problems(stringify(doc)), []);
});

test('commands / recreates：按分隔符切命令、引号去掉、注释行不算', () => {
  assert.deepEqual(commands('a b; c "d"\n# docker compose up\nx'), [['a', 'b'], ['c', 'd'], ['x']]);
  assert.equal(recreates(['docker', 'compose', '-p', 'crm', 'ps']), false);
  assert.equal(recreates(['docker', 'compose', 'up', '-d']), true);
});
