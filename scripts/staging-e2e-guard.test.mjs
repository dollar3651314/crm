// staging-e2e 第一步"只从 staging 分支运行；staging 环境限定了部署分支"的机器检查（PR #10 运维安全复审 🟡N2）：
// 从 .github/workflows/staging-e2e.yml 里取出这一步的脚本，用假的 curl 喂各种环境设置，核对只有"Selected branches、只有 staging 这一个分支"放行；
// 读不到设置、Protected branches、名单里多了别的、是 tag 都拒绝（以前读不到只给警告）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync, mkdtempSync, chmodSync, rmSync, existsSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const wf = readFileSync(join(root, '.github/workflows/staging-e2e.yml'), 'utf8');
const m = wf.match(/- name: 只从 staging 分支运行[^\n]*\n(?:(?! {6}- )[^\n]*\n)*? {8}run: \|\n((?: {10}[^\n]*\n)+)/);

const hasJq = spawnSync('sh', ['-c', 'command -v jq'], { encoding: 'utf8' }).status === 0;

function guard(envJson, policiesJson, ref = 'refs/heads/staging') {
  const dir = mkdtempSync(join(tmpdir(), 'crm-n2-'));
  const bin = join(dir, 'bin');
  spawnSync('mkdir', [bin]);
  // 假 curl：deployment-branch-policies 回 pol，别的回 env；文件不存在 = 接口读不到（curl -f 的退出码 22）
  writeFileSync(join(bin, 'curl'), `#!/bin/sh\nfor a; do u=$a; done\ncase "$u" in *deployment-branch-policies) f=${dir}/pol ;; *) f=${dir}/env ;; esac\n[ -f "$f" ] || exit 22\ncat "$f"\n`);
  chmodSync(join(bin, 'curl'), 0o755);
  if (envJson !== null) writeFileSync(join(dir, 'env'), JSON.stringify(envJson));
  if (policiesJson !== null) writeFileSync(join(dir, 'pol'), JSON.stringify(policiesJson));
  const script = m[1].replace(/^ {10}/gm, '');
  const r = spawnSync('bash', ['-e', '-c', script], { env: { ...process.env, PATH: `${bin}:${process.env.PATH}`, GITHUB_REF: ref, REPO: 'o/r', GH_TOKEN: 't' }, encoding: 'utf8' });
  if (existsSync(dir)) rmSync(dir, { recursive: true, force: true });
  return { status: r.status, out: r.stdout + r.stderr };
}

const OK_ENV = { name: 'staging', deployment_branch_policy: { protected_branches: false, custom_branch_policies: true } };
const OK_POL = { branch_policies: [{ name: 'staging', type: 'branch' }] };

test('工作流里找得到这一步的脚本', () => {
  assert.ok(m, 'staging-e2e.yml 里没有"只从 staging 分支运行"那一步的 run 脚本');
  assert.doesNotMatch(m[1], /::warning::/, '读不到设置不能只给警告');
});

test('只有 Selected branches、名单只有 staging 这一个分支时放行', (t) => {
  if (!hasJq) {
    assert.ok(!process.env.CI, 'CI 上没有 jq：这条测试不能跳过');
    t.skip('这台机器没有 jq（CI 上会跑）');
    return;
  }
  const r = guard(OK_ENV, OK_POL);
  assert.equal(r.status, 0, r.out);
});

test('反例：分支不对、读不到设置、没限定、Protected branches、两样都没选、名单多了别的、是 tag、通配符都拒绝', (t) => {
  if (!hasJq) {
    assert.ok(!process.env.CI, 'CI 上没有 jq：这条测试不能跳过');
    t.skip('这台机器没有 jq（CI 上会跑）');
    return;
  }
  const cases = [
    ['从 main 运行', [OK_ENV, OK_POL, 'refs/heads/main'], /只能从 staging 分支运行/],
    ['读不到环境设置', [null, OK_POL], /读不到 staging 环境的保护设置/],
    ['没限定部署分支', [{ deployment_branch_policy: null }, OK_POL], /没有限定部署分支/],
    ['Protected branches', [{ deployment_branch_policy: { protected_branches: true, custom_branch_policies: false } }, OK_POL], /Protected branches/],
    ['两样都没选', [{ deployment_branch_policy: { protected_branches: false, custom_branch_policies: false } }, OK_POL], /部署分支设置认不出来/],
    ['读不到名单', [OK_ENV, null], /读不到 staging 环境的部署分支名单/],
    ['名单多了 main', [OK_ENV, { branch_policies: [{ name: 'staging', type: 'branch' }, { name: 'main', type: 'branch' }] }], /应只有 staging/],
    ['是 tag 不是分支', [OK_ENV, { branch_policies: [{ name: 'staging', type: 'tag' }] }], /应只有 staging/],
    ['通配符', [OK_ENV, { branch_policies: [{ name: 'stag*', type: 'branch' }] }], /应只有 staging/],
    ['名单为空', [OK_ENV, { branch_policies: [] }], /应只有 staging/],
  ];
  for (const [name, args, msg] of cases) {
    const r = guard(...args);
    assert.notEqual(r.status, 0, `${name}：应拒绝，实际放行了。${r.out}`);
    assert.match(r.out, msg, name);
  }
});

// Step Summary 那一步（PR #11 测试审查 🟢2）：on / off / 认不出的值各写什么
const sm = wf.match(/- name: 本次模式写进 Step Summary[^\n]*\n(?:(?! {6}- )[^\n]*\n)*? {8}run: \|\n((?: {10}[^\n]*\n)+)/);
function summary(value) {
  const dir = mkdtempSync(join(tmpdir(), 'crm-sum-'));
  const out = join(dir, 'summary.md');
  const r = spawnSync('bash', ['-e', '-c', sm[1].replace(/^ {10}/gm, '')], { env: { ...process.env, CRM_STAGING_IP_ALLOWLIST: value, GITHUB_STEP_SUMMARY: out }, encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  const text = readFileSync(out, 'utf8');
  rmSync(dir, { recursive: true, force: true });
  return text;
}

test('Step Summary：白名单 on（含没填）写"测试管理员路径未验证"，off 写核对了正常路径，认不出的值写"变量值不认识"', () => {
  assert.ok(sm, 'staging-e2e.yml 里没有写 Step Summary 那一步');
  for (const v of ['', 'on', 'ON']) assert.match(summary(v), /白名单 on：测试管理员路径未验证/, v);
  assert.match(summary('off'), /白名单 off：核对了测试管理员的正常路径/);
  const bad = summary('yes');
  assert.match(bad, /变量值不认识：CRM_STAGING_IP_ALLOWLIST=yes/);
  assert.doesNotMatch(bad, /白名单 on|白名单 off/);
});
