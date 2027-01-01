test('deploy/crm 的 TOOL_SERIAL 正好一行、不比目标分支上的小（crm-compose-gate#6 防降级）', () => {
  const ref = process.env.GITHUB_BASE_REF || (process.env.GITHUB_REF_NAME === 'main' ? 'main' : 'staging');
  const g = spawnSync('git', ['show', `origin/${ref}:deploy/crm`], { cwd: root, encoding: 'utf8', maxBuffer: 1 << 26 });
  assert.equal(g.status, 0, `读不到 origin/${ref} 上的 deploy/crm（先 git fetch origin ${ref}）：${g.stderr}`);
  assert.deepEqual(toolSerialProblems(readFileSync(join(root, 'deploy', 'crm'), 'utf8'), g.stdout), []);
});

test('反例：TOOL_SERIAL 没有、两行、缩进、0、带字母、10 位 → 报；比目标分支小 → 报；目标分支没有这一行（旧版）或相等、更大 → 不报', () => {
  const crm = (v) => `#!/bin/bash\n${v}\nset -e\n`;
  for (const bad of ['', 'TOOL_SERIAL=1\nTOOL_SERIAL=2', '  TOOL_SERIAL=1', 'TOOL_SERIAL=0', 'TOOL_SERIAL=1a', 'TOOL_SERIAL=1234567890', 'TOOL_SERIAL=01', 'TOOL_SERIAL="1"']) {
    assert.match(toolSerialProblems(crm(bad), '').join('\n'), /TOOL_SERIAL= 应当正好一行/, JSON.stringify(bad));
  }
  assert.match(toolSerialProblems(crm('TOOL_SERIAL=2'), crm('TOOL_SERIAL=3')).join('\n'), /从 3 改小成了 2：只增不减/);
  assert.match(toolSerialProblems(crm('TOOL_SERIAL=9'), crm('TOOL_SERIAL=10')).join('\n'), /从 10 改小成了 9/, '按数字比，不按字符串');
  for (const [now, base] of [['TOOL_SERIAL=1', '# 旧版没有这一行'], ['TOOL_SERIAL=3', 'TOOL_SERIAL=3'], ['TOOL_SERIAL=4', 'TOOL_SERIAL=3']]) {
    assert.deepEqual(toolSerialProblems(crm(now), crm(base)), [], `${now} / ${base}`);
  }
});

// 项目地图"环境"一节里给 Amos 粘贴的整段（首次部署 + 域名和 HTTPS）的机器检查（PR #10 运维安全审查 🟡③、C158）：
//   ① 整段里写的三个部署文件校验值 = 仓库里 deploy/ 对应文件的 SHA-256（改了部署文件不更新项目地图就红）；
//   ② 整段能被 bash 解析（bash -n）；
//   ③ 每一步（"# ①"…"# ⑨"开头的注释）都写明副作用：要么"只读"，要么"改了什么"并给出"撤销"；
//   ④ 会在终端打印一次性凭据的那一节（整段里的一步，或 Amos 步骤里的一条）必须有"遮住"或"打码"的提醒（PR #10 运维安全复审 🟡N1；
//      底线 1"截图前提醒打码"已写进做法还是漏了，按 C165 ③ 改成机器检查）；
//   ⑤ 步骤号从 ① 起连续、不缺不重，"# ①"…"# ⑳"只许出现在行首（上一步末尾少了换行会把下一步的说明粘成命令参数，PR #11 运维安全复审 🟡A）；
//   ⑥ 让 Amos 停 crm 的地方（项目地图这一节、deploy/crm 的输出）必须同时 disable --now crm-deploy.timer、stop crm-deploy.service，
//      不然一分钟内被 crm update 拉起来（同上 🟡B），或正在跑的那次 crm update 跑完再拉起来（运维安全终审 🟡C）。
//   ⑦ 第 ① 步查 AAAA：没有记录算没有，别的报错只提醒不停下、提醒要打出来（运维安全终审 🟡D）。
//   ⑧ deploy/crm 里写死的编排校验值（KNOWN_COMPOSE_TEST / _PROD，crm-compose-gate#5，#305 方案第 4 轮 B 4.3）= 同一提交 deploy/compose.yml / compose.prod.yml 的 SHA-256：
//      update-compose 只认这两个值，改编排不改工具就红；compose.public.yml 不在白名单里（本机叠加文件，来自工具同目录），改它不报。
//   ⑨ deploy/crm 的工具版本号 TOOL_SERIAL（crm-compose-gate#6，#305 审查 crm-review#37 🔴1 防降级）：正好一行 TOOL_SERIAL=<1～9 位正整数>（tool-verify 按这个格式读），
//      且不比目标分支（PR 的 base；push 到 main 比 main，其他比 staging）上的小——只增不减，tool-verify 才能拿它挡"受信分支上的旧提交"。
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

const CIRCLED = '①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳';
/** 整段里步骤号的问题：不是从 ① 起连续、有重复，或者步骤号没在行首（粘在上一行末尾） */
export function stepNumberProblems(block) {
  const out = [];
  const nums = [];
  block.split('\n').forEach((l, i) => {
    const head = l.match(/^# ([①-⑳])/);
    if (head) nums.push(head[1]);
    const rest = head ? l.slice(3) : l;
    if (/# [①-⑳]/.test(rest)) out.push(`第 ${i + 1} 行中间出现步骤号（上一步少了换行？）：${l.slice(0, 60)}`);
  });
  const want = [...CIRCLED].slice(0, nums.length);
  if (nums.join('') !== want.join('')) out.push(`步骤号应从 ① 起连续不缺不重：现在是 ${nums.join('')}`);
  return out;
}

/** deploy/crm 里写死的编排校验值和编排文件对不上的地方（files：{ 'compose.yml': 内容, 'compose.prod.yml': 内容, … }，只看这两份） */
export function knownComposeProblems(crmText, files) {
  const out = [];
  for (const [name, file] of [['KNOWN_COMPOSE_TEST', 'compose.yml'], ['KNOWN_COMPOSE_PROD', 'compose.prod.yml']]) {
    const m = [...crmText.matchAll(new RegExp(`^${name}=(.*)$`, 'gm'))];
    if (m.length !== 1 || !/^[0-9a-f]{64}$/.test(m[0][1])) { out.push(`deploy/crm 里 ${name}= 应当正好一行 64 位小写十六进制（找到 ${m.length} 行）`); continue; }
    const real = createHash('sha256').update(files[file]).digest('hex');
    if (m[0][1] !== real) out.push(`deploy/${file} 改过了：把 deploy/crm 里的 ${name} 改成 ${real}（再按"编排改了以后先 crm tool-verify 换工具，再 update-compose"上线）`);
  }
  return out;
}

/** deploy/crm 的 TOOL_SERIAL 的问题（baseText：目标分支上的 deploy/crm，没有这一行的旧版当 0） */
export function toolSerialProblems(crmText, baseText) {
  const m = [...crmText.matchAll(/^TOOL_SERIAL=(.*)$/gm)];
  if (m.length !== 1 || !/^[1-9][0-9]{0,8}$/.test(m[0][1])) return [`deploy/crm 里 TOOL_SERIAL= 应当正好一行、顶格、1～9 位正整数（找到 ${m.length} 行）`];
  const b = [...(baseText ?? '').matchAll(/^TOOL_SERIAL=([0-9]{1,9})$/gm)];
  const base = b.length ? Number(b[0][1]) : 0;
  return Number(m[0][1]) < base ? [`deploy/crm 的 TOOL_SERIAL 从 ${base} 改小成了 ${m[0][1]}：只增不减（改小了 tool-verify 就挡不住换回旧工具）`] : [];
}

/** 停 crm 的命令（docker compose -p crm stop …）所在的那一行没有先停用 crm-deploy.timer（要 disable --now：只 stop 的话服务器重启后定时器又起来，PR #11 产品复审 🟢3）
 *  再停正在跑的 crm-deploy.service（oneshot 的 crm update 跑完会再 up -d，PR #11 运维安全终审 🟡C） */
export function stopWithoutTimer(text) {
  return text
    .split('\n')
    .filter((l) => /docker compose -p crm stop\b/.test(l) && !/systemctl disable --now crm-deploy\.timer && sudo systemctl stop crm-deploy\.service && /.test(l))
    .map((l) => l.trim().slice(0, 80));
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

test('deploy/crm 里写死的编排校验值 = deploy/compose.yml / compose.prod.yml 的实际 SHA-256（crm-compose-gate#5）', () => {
  const read = (f) => readFileSync(join(root, 'deploy', f));
  assert.deepEqual(knownComposeProblems(readFileSync(join(root, 'deploy', 'crm'), 'utf8'), { 'compose.yml': read('compose.yml'), 'compose.prod.yml': read('compose.prod.yml') }), []);
});

test('反例：只改 compose.public.yml 不报（不在白名单里）；改 compose.yml / compose.prod.yml 不改工具 → 报；工具里那一行缺了、重复、不是 64 位 → 报', () => {
  const crm = readFileSync(join(root, 'deploy', 'crm'), 'utf8');
  const files = { 'compose.yml': readFileSync(join(root, 'deploy', 'compose.yml')), 'compose.prod.yml': readFileSync(join(root, 'deploy', 'compose.prod.yml')), 'compose.public.yml': readFileSync(join(root, 'deploy', 'compose.public.yml')) };
  assert.deepEqual(knownComposeProblems(crm, { ...files, 'compose.public.yml': Buffer.concat([files['compose.public.yml'], Buffer.from('# 改了\n')]) }), [], '只改 compose.public.yml');
  assert.match(knownComposeProblems(crm, { ...files, 'compose.yml': Buffer.concat([files['compose.yml'], Buffer.from('# 改了\n')]) }).join('\n'), /^deploy\/compose\.yml 改过了：把 deploy\/crm 里的 KNOWN_COMPOSE_TEST 改成 [0-9a-f]{64}/);
  assert.match(knownComposeProblems(crm, { ...files, 'compose.prod.yml': Buffer.from('services: {}\n') }).join('\n'), /^deploy\/compose\.prod\.yml 改过了：把 deploy\/crm 里的 KNOWN_COMPOSE_PROD/);
  assert.match(knownComposeProblems(crm.replace(/^KNOWN_COMPOSE_TEST=.*\n/m, ''), files).join('\n'), /KNOWN_COMPOSE_TEST= 应当正好一行 64 位小写十六进制（找到 0 行）/);
  assert.match(knownComposeProblems(crm.replace(/^(KNOWN_COMPOSE_PROD=.*\n)/m, '$1$1'), files).join('\n'), /KNOWN_COMPOSE_PROD= 应当正好一行.*（找到 2 行）/);
  assert.match(knownComposeProblems(crm.replace(/^KNOWN_COMPOSE_PROD=.*$/m, 'KNOWN_COMPOSE_PROD=${X:-abc}'), files).join('\n'), /KNOWN_COMPOSE_PROD= 应当正好一行/);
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

test('整段的步骤号从 ① 起连续、只在行首', () => {
  assert.deepEqual(stepNumberProblems(fence[1]), []);
  assert.ok(fence[1].split('\n').filter((l) => /^# [①-⑳]/.test(l)).length >= 9);
});

test('反例：步骤号粘在上一行末尾、跳号、重复都会报出来', () => {
  const glued = ['# ① 只读', 'echo a', '# ② 只读', 'echo "✓ 好了"# ③ 核对。只读', 'curl x'].join('\n');
  const p = stepNumberProblems(glued);
  assert.ok(p.some((x) => x.includes('第 4 行中间出现步骤号')), JSON.stringify(p));
  assert.ok(stepNumberProblems(['# ① 只读', 'echo "✓"# ② 核对。只读', '# ③ 只读'].join('\n')).some((x) => x.includes('①③')), '粘掉的 ② 不算一步，后面就跳号');
  assert.ok(stepNumberProblems(['# ① 只读', '# ③ 只读'].join('\n')).some((x) => x.includes('①③')));
  assert.ok(stepNumberProblems(['# ① 只读', '# ② 只读', '# ② 只读'].join('\n')).some((x) => x.includes('①②②')));
  assert.deepEqual(stepNumberProblems(['# ① 只读', '#    说明里提到第 ② 步不算', '# ② 只读'].join('\n')), []);
});

test('让 Amos 停 crm 的地方都先停 crm-deploy.timer（项目地图这一节、deploy/crm 的输出）', () => {
  assert.deepEqual(stopWithoutTimer(section), []);
  assert.deepEqual(stopWithoutTimer(readFileSync(join(root, 'deploy', 'crm'), 'utf8')), []);
  assert.ok(section.match(/systemctl disable --now crm-deploy\.timer && sudo systemctl stop crm-deploy\.service && cd \/opt\/crm && sudo docker compose -p crm stop crm-app web/g).length >= 2, '⑨ 和第 4 步都要写');
});

test('反例：只写 docker compose stop、没停定时器、定时器只 stop、没停正在跑的 crm-deploy.service 的都会报出来；down（拆掉整套的撤销说明）不在此列', () => {
  const md = [
    '  4. 出事了马上 `cd /opt/crm && sudo docker compose -p crm stop crm-app web` 再找研发。',
    '  5. 出事了 `sudo systemctl disable --now crm-deploy.timer && sudo systemctl stop crm-deploy.service && cd /opt/crm && sudo docker compose -p crm stop crm-app web`。',
    '  6. 出事了 `sudo systemctl stop crm-deploy.timer && sudo systemctl stop crm-deploy.service && cd /opt/crm && sudo docker compose -p crm stop crm-app web`（只 stop 定时器，重启后又起来）。',
    '  7. 出事了 `sudo systemctl disable --now crm-deploy.timer && cd /opt/crm && sudo docker compose -p crm stop crm-app web`（没停正在跑的那次 crm update）。',
    '#    撤销：cd /opt/crm && docker compose -p crm down（加 -v 连数据库一起删）',
  ].join('\n');
  const p = stopWithoutTimer(md);
  assert.equal(p.length, 3, JSON.stringify(p));
  assert.ok(p[0].startsWith('4. 出事了'));
  assert.ok(p[1].startsWith('6. 出事了'));
  assert.ok(p[2].startsWith('7. 出事了'));
});

// 第 ① 步的 AAAA 检查（PR #11 运维安全终审 🟡D）：把整段里那段 python 原样取出来，换掉 getaddrinfo 跑各种情况
const AAAA = fence[1].match(/^v6=\$\(python3 -c '([\s\S]*?)' "\$D"(.*)$/m);
function aaaa(mode) {
  const harness = [
    'import os, socket, sys',
    'mode = sys.argv[1]',
    'def fake(host, port, family=0, *a, **k):',
    '    if mode == "has": return [(socket.AF_INET6, 1, 6, "", ("2606:4700::1", 0, 0, 0)), (socket.AF_INET6, 1, 6, "", ("::ffff:1.2.3.4", 0, 0, 0))]',
    '    if mode == "none": return []',
    '    code = {"nodata": getattr(socket, "EAI_NODATA", -5), "noname": socket.EAI_NONAME, "again": socket.EAI_AGAIN, "fail": socket.EAI_FAIL}[mode]',
    '    raise socket.gaierror(code, "fake " + mode)',
    'socket.getaddrinfo = fake',
    'sys.argv = ["-c", "crm.example.test"]',
    'exec(compile(os.environ["PROG"], "aaaa", "exec"))',
  ].join('\n');
  return spawnSync('python3', ['-c', harness, mode], { encoding: 'utf8', env: { ...process.env, PROG: AAAA[1] } });
}

test('第 ① 步查 AAAA：没有记录（EAI_NODATA / EAI_NONAME）算没有、不提醒；别的报错打 ⚠ 提醒但不停下；查到就列出来', () => {
  assert.ok(AAAA, '整段里找不到 v6=$(python3 -c ...) 那一行');
  assert.doesNotMatch(AAAA[2], /2>\s*\/dev\/null/, '提醒走 stderr，不能被吞掉');
  for (const m of ['nodata', 'noname', 'none']) {
    const r = aaaa(m);
    assert.equal(r.status, 0, m + r.stderr);
    assert.equal(r.stdout.trim(), '', m);
    assert.equal(r.stderr, '', m);
  }
  for (const m of ['again', 'fail']) {
    const r = aaaa(m);
    assert.equal(r.status, 0, m + r.stderr);
    assert.equal(r.stdout.trim(), '', m);
    assert.match(r.stderr, /⚠ AAAA 没查成（.*fake .*），请到 Cloudflare 人工确认没有 AAAA/, m);
  }
  const has = aaaa('has');
  assert.equal(has.status, 0, has.stderr);
  assert.deepEqual(has.stdout.trim().split('\n'), ['2606:4700::1', '::ffff:1.2.3.4'], '::ffff: 那行由后面的 grep 去掉');
  assert.match(fence[1], /if grep -q ':' <<< "\$v6"; then echo "✗ \$D 有 AAAA 记录/);
});
