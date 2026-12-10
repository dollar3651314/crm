// 项目地图"环境"一节里给 Amos 粘贴的整段（首次部署 + 域名和 HTTPS）的机器检查（PR #10 运维安全审查 🟡③、C158）：
//   ① 整段里写的三个部署文件校验值 = 仓库里 deploy/ 对应文件的 SHA-256（改了部署文件不更新项目地图就红）；
//   ② 整段能被 bash 解析（bash -n）；
//   ③ 每一步（"# ①"…"# ⑨"开头的注释）都写明副作用：要么"只读"，要么"改了什么"并给出"撤销"。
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
const fence = section.match(/```bash\nsudo bash -euo pipefail <<'EOF'\n([\s\S]*?)\nEOF\n```/);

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
