// 项目地图"环境"一节里给 Amos 粘贴的整段（首次部署 + 域名和 HTTPS）的机器检查（PR #10 运维安全审查 🟡③、C158）：
//   ① 整段里写的三个部署文件校验值 = 仓库里 deploy/ 对应文件的 SHA-256（改了部署文件不更新项目地图就红）；
//   ② 整段能被 bash 解析（bash -n）；
//   ③ 每一步（"# ①"…"# ⑨"开头的注释）都写明副作用：要么"只读"，要么"改了什么"并给出"撤销"；
//   ④ 会在终端打印一次性凭据的那一节（整段里的一步，或 Amos 步骤里的一条）必须有"遮住"或"打码"的提醒（PR #10 运维安全复审 🟡N1；
//      底线 1"截图前提醒打码"已写进做法还是漏了，按 C165 ③ 改成机器检查）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const map = readFileSync(join(root, '项目地图.md'), 'utf8');
const start = map.indexOf('### 首次部署到测试服');
assert.ok(start >= 0, '项目地图里没有"首次部署到测试服"一节');
const section = map.slice(start, map.indexOf('\n## ', start));
const FENCE = /```bash\nsudo bash -euo pipefail <<'EOF'\n([\s\S]*?)\nEOF\n```/;
const fence = section.match(FENCE);

// 会打印一次性凭据（超管邀请链接等）的命令或说法；以后再有打印凭据的命令加在这里
const PRINTS_CREDENTIAL = [/\badmin-init\b/, /打印的(邀请)?链接/, /邀请链接/];
const MASK = /遮住|打码/;

/** 把"首次部署"一节切成"节"：整段里的每一步（# ①… 到下一步之前，注释和命令都算），和 Amos 步骤里的每一条（"  N. "开头到下一条之前） */
export function chunks(sectionMd) {
  const out = [];
  const f = sectionMd.match(FENCE);
  if (f) {
    let cur = null;
    for (const l of f[1].split('\n')) {
      if (/^# [①-⑳]/.test(l)) { if (cur) out.push(cur); cur = l; } else if (cur !== null) cur += '\n' + l;
    }
    if (cur) out.push(cur);
  }
  const outside = f ? sectionMd.replace(f[0], '') : sectionMd;
  let item = null;
  for (const l of outside.split('\n')) {
    if (/^ {2}\d+\. /.test(l)) { if (item) out.push(item); item = l; } else if (/^- /.test(l) || /^#/.test(l)) { if (item) out.push(item); item = null; } else if (item !== null) item += '\n' + l;
  }
  if (item) out.push(item);
  return out;
}

/** 打印凭据却没写"遮住 / 打码"的节 */
export function maskProblems(sectionMd) {
  return chunks(sectionMd).filter((c) => PRINTS_CREDENTIAL.some((r) => r.test(c)) && !MASK.test(c)).map((c) => c.slice(0, 60));
}

test('项目地图里的整段：找得到', () => {
  assert.ok(fence, '"首次部署到测试服"一节里没有 sudo bash -euo pipefail <<\'EOF\' … EOF 的整段');
});

test('整段里的部署文件校验值和 deploy/ 里的文件一致', () => {
  const sums = [...fence[1].matchAll(/^([0-9a-f]{64}) {2}(\S+)$/gm)].map((m) => [m[2], m[1]]);
  assert.deepEqual(sums.map(([f]) => f).sort(), ['compose.public.yml', 'compose.yml', 'crm']);
  for (const [f, sum] of sums) {
    const real = createHash('sha256').update(readFileSync(join(root, 'deploy', f))).digest('hex');
    assert.equal(sum, real, `deploy/${f} 改过了：把项目地图整段里的校验值改成 ${real}`);
  }
});

test('整段能被 bash 解析', () => {
  const r = spawnSync('bash', ['-n'], { input: fence[1], encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
});

test('每一步都写明副作用：只读，或"改了什么"加"撤销"', () => {
  const lines = fence[1].split('\n');
  const steps = [];
  lines.forEach((l, i) => {
    if (/^# [①-⑳]/.test(l)) {
      // 一步的说明 = 这一行加上紧跟着的注释行
      let text = l;
      for (let j = i + 1; j < lines.length && lines[j].startsWith('#'); j++) text += lines[j];
      steps.push(text);
    }
  });
  assert.ok(steps.length >= 5, `只找到 ${steps.length} 步`);
  for (const s of steps) {
    const readOnly = /只读/.test(s) && !/改了什么/.test(s);
    assert.ok(readOnly || (/改了什么/.test(s) && /撤销/.test(s)), `这一步没写清副作用（要么写"只读"，要么写"改了什么"和"撤销"）：${s.slice(0, 60)}`);
  }
});

test('打印一次性凭据的每一节都提醒"遮住 / 打码"', () => {
  const all = chunks(section);
  assert.ok(all.some((c) => /admin-init/.test(c) && /^# ⑨/.test(c)), '整段第 ⑨ 步没切出来');
  assert.ok(all.some((c) => /^ {2}\d+\. 浏览器打开上一步打印的链接/.test(c)), 'Amos 打开邀请链接那一条没切出来');
  assert.deepEqual(maskProblems(section), []);
});

test('反例：打印凭据的节没写"遮住 / 打码"会报出来，写了的、不打印凭据的不报', () => {
  const md = [
    '### 首次部署到测试服',
    '- 前提：说明',
    '  1. 打开 Cloudflare 加记录。',
    '  2. 粘贴：',
    '```bash',
    "sudo bash -euo pipefail <<'EOF'",
    '# ① 只读',
    'echo ok',
    '# ② 建超管。改了什么：库里一行。撤销：无',
    '/opt/crm/crm admin-init --email "$AE" --confirm',
    '# ③ 再建一次。改了什么：库里一行。撤销：无。截图先遮住整条链接',
    '/opt/crm/crm admin-init --email "$AE" --confirm',
    'EOF',
    '```',
    '  3. 浏览器打开上一步打印的链接：设密码。',
    '  4. 浏览器打开上一步打印的链接：设密码。截图前打码。',
    '- 以后：说明',
  ].join('\n');
  const p = maskProblems(md);
  assert.equal(p.length, 2, JSON.stringify(p));
  assert.ok(p[0].startsWith('# ② 建超管'));
  assert.ok(p[1].startsWith('  3. 浏览器打开'));
});
