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

// ---- crm-tools#3（#353 复审 crm-review#88）----
const SAVE_ALL = 'for c in $(docker ps -aq --filter label=com.docker.compose.project=crm); do docker logs "$c" >> "$RUNNER_TEMP/before.log" 2>&1; done';

test('绕过（🟡1）：存日志的文件被扫描那一步用 > 重写（真 ci.yml 的扫描 done > stack.log）→ 报', () => {
  const run = 'for c in $(docker ps -aq); do docker logs "$c" >> "$RUNNER_TEMP/stack.log" 2>&1; done\ndocker compose -p crm up -d crm-app';
  for (const job of ['e2e', 'e2e-demo']) assert.equal(problems(withStep(job, run)).length, 1, `${job}：存进 stack.log 又被扫描 > 冲掉，要报`);
});

test('绕过（🟡1）：扫描那一步只"提到"存日志的文件、没真读 → 报', () => {
  const run = `${SAVE_ALL}\ndocker compose -p crm up -d crm-app`;
  const scans = [
    '# 也扫 "$RUNNER_TEMP/before.log"\nnode scripts/scan-log-leaks.mjs "$RUNNER_TEMP/stack.log"',
    'node scripts/scan-log-leaks.mjs "$RUNNER_TEMP/stack.log" # "$RUNNER_TEMP/before.log"',
    'echo "扫 $RUNNER_TEMP/before.log"\necho "$RUNNER_TEMP/before.log"\nnode scripts/scan-log-leaks.mjs "$RUNNER_TEMP/stack.log"',
    'docker logs x > "$RUNNER_TEMP/before.log"\nnode scripts/scan-log-leaks.mjs "$RUNNER_TEMP/before.log"',
    ': > "$RUNNER_TEMP/before.log"; node scripts/scan-log-leaks.mjs "$RUNNER_TEMP/before.log"',
  ];
  for (const scan of scans) assert.equal(problems(withStep('e2e-demo', run, scan)).length, 1, `没拦住：${scan}`);
});

test('绕过（🟡1）：存下来以后、扫描之前被清空（> / >| / tee 不带 -a / rm / truncate）→ 报；tee -a 不算清空', () => {
  const scan = 'node scripts/scan-log-leaks.mjs "$RUNNER_TEMP/before.log"';
  for (const clear of ['echo > "$RUNNER_TEMP/before.log"', 'true >| "$RUNNER_TEMP/before.log"', 'echo x | tee "$RUNNER_TEMP/before.log"',
    'rm -f "$RUNNER_TEMP/before.log"', 'truncate -s 0 "$RUNNER_TEMP/before.log"']) {
    assert.equal(problems(withStep('e2e-demo', `${SAVE_ALL}\ndocker compose -p crm up -d crm-app\n${clear}`, scan)).length, 1, `没拦住：${clear}`);
  }
  assert.deepEqual(problems(withStep('e2e-demo', `${SAVE_ALL}\ndocker compose -p crm up -d crm-app\necho x | tee -a "$RUNNER_TEMP/before.log"`, scan)), []);
});

test('放行：存进别的文件、扫描真读它（参数 / < 输入 / cat 进 stack.log），读之后再重写也不影响', () => {
  const run = `${SAVE_ALL}\ndocker compose -p crm up -d crm-app`;
  for (const scan of ['node scripts/scan-log-leaks.mjs "$RUNNER_TEMP/stack.log" "$RUNNER_TEMP/before.log"',
    'node x.mjs < "$RUNNER_TEMP/before.log"', 'cat "$RUNNER_TEMP/before.log" > "$RUNNER_TEMP/stack.log"; node s.mjs "$RUNNER_TEMP/stack.log"']) {
    assert.deepEqual(problems(withStep('e2e-demo', run, scan)), [], scan);
  }
});

test('绕过（🟢1）：docker stop 后 container prune / system prune、docker 全局参数（--context、-H）、compose 全局参数、认不出的参数 → 都报', () => {
  const runs = [
    'docker stop crm-crm-app-1; docker container prune -f',
    'docker stop crm-crm-app-1 && docker system prune -f',
    'docker --context default compose -p crm up -d crm-app',
    'docker -H unix:///var/run/docker.sock rm -f crm-crm-app-1',
    'docker --log-level=error container rm crm-crm-app-1',
    'docker-compose --env-file "$RUNNER_TEMP/crm-stack.env" -f deploy/compose.yml up -d crm-app',
    'docker compose --project-directory . --profile x down',
    'docker compose --some-new-flag v up -d crm-app',
    'docker compose --some-new-switch up -d crm-app',
  ];
  for (const r of runs) assert.equal(problems(withStep('e2e', r)).length, 1, `没拦住：${r}`);
});

test('绕过（🟢1）：只存了别的容器的日志再重建 crm-app、只存了一个容器再整套 down → 报；存的正是要重建的那个 → 放行', () => {
  const scan = 'node scripts/scan-log-leaks.mjs "$RUNNER_TEMP/before.log"';
  const bad = [
    'docker logs crm-mysql-1 >> "$RUNNER_TEMP/before.log" 2>&1\ndocker compose -p crm up -d crm-app',
    'docker compose -p crm logs mysql >> "$RUNNER_TEMP/before.log"\ndocker compose -p crm up -d --force-recreate crm-app',
    'docker logs crm-crm-app-1 >> "$RUNNER_TEMP/before.log" 2>&1\ndocker compose -p crm down',
    'docker logs crm-crm-app-1 >> "$RUNNER_TEMP/before.log" 2>&1\ndocker compose -p crm up -d --force-recreate',
    'docker logs "$c" >> "$RUNNER_TEMP/before.log"\ndocker compose -p crm up -d crm-app',
  ];
  for (const r of bad) assert.equal(problems(withStep('e2e-demo', r, scan)).length, 1, `没拦住：${r}`);
  const good = [
    'docker logs crm-crm-app-1 >> "$RUNNER_TEMP/before.log" 2>&1\ndocker compose -p crm up -d --no-build crm-app',
    'docker compose -p crm logs crm-app >> "$RUNNER_TEMP/before.log"\ndocker rm -f crm-crm-app-1',
    'docker compose -p crm logs >> "$RUNNER_TEMP/before.log"\ndocker compose -p crm down',
  ];
  for (const r of good) assert.deepEqual(problems(withStep('e2e-demo', r, scan)), [], r);
});

test('不误拦（🟢2）：compose 只看第一个子命令——exec / run / logs / ps 后面出现 rm、up、create、down 都不算；docker exec / system df 也不算', () => {
  const runs = [
    'docker compose -p crm exec -T crm-app rm -f /tmp/x',
    'docker compose -p crm --env-file "$RUNNER_TEMP/crm-stack.env" exec mysql mysql -e "create table t (id int)"',
    'docker compose -p crm logs crm-app | grep up',
    'docker compose -p crm run --rm crm-app echo down',
    'docker compose -p crm ps up',
    'docker-compose -p crm exec crm-app rm x',
    'docker exec crm-crm-app-1 rm -f /tmp/x',
    'docker system df; docker container ls -a',
  ];
  for (const r of runs) assert.deepEqual(problems(withStep('e2e', r)), [], `误拦：${r}`);
  assert.equal(recreates(['docker', 'compose', '-p', 'crm', 'exec', 'crm-app', 'rm', 'x']), false);
  assert.equal(recreates(['docker', 'compose', '-p', 'crm', 'rm', '-f', 'crm-app']), true);
});
