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
import { TOOL_SERIAL_EXEMPT } from './tool-serial-exempt.mjs';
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

// ⑩ 安全相关的改动要升 TOOL_SERIAL（crm-batch-b#1，#305 审查 crm-review#39 🟡；范围主会话 01-01 定）：deploy/crm 里下面这些函数或顶格变量的内容
//    （去掉整行注释和空行后）和目标分支上的不一样，TOOL_SERIAL 就要比目标分支大；别的部分改了可以不升。
//    范围：下载、校验（sha256、tool-verify、KNOWN_COMPOSE_*）、update-compose、备份和恢复、对外打印容器文字（safe_text）、sudo 和权限。
//    函数定义只许顶格写成 `名字() {` 或 `名字() (`（子 shell；一行函数 `名字() { …; }` 也行）；`function 名字`、`名字(){`、`名字 () {`、缩进的（嵌套）定义、同名函数定义两次直接报
//    （#333 审查 crm-review#54 🔴1：别的写法认不出，会被算进前一个函数的区段，在文件末尾重新定义 safe_text、在 main 里重定义 guard_paths 都查不出）。
//    名字以 restore_、backup_、tool_、compose_、operators_、loadtest_、ops_ 开头的函数要么在名单里，要么在 TOOL_SERIAL_EXEMPT 里（scripts/tool-serial-exempt.mjs，那张表不能加条目，规矩写在那个文件开头）。
//    拦不了：安全相关的代码写在名单外、前缀也不在上面的函数里（新函数要自己判断算不算、算就加进名单）；eval / source 拼出来的定义；heredoc 里以 # 开头的行（整行注释一律不比，遗留）。
export const SECURITY_FUNCS = [
  // 下载、校验
  'install_docker', 'tool_version_check', 'tool_fetch', 'tool_verify_manual', 'cmd_tool_verify', 'known_compose',
  'loadtest_path_ok', 'loadtest_check_scripts', 'loadtest_sha_ok', 'loadtest_stage', 'loadtest_docker_cli', 'loadtest_work', 'loadtest_unstage',
  'loadtest_out_check', 'loadtest_out_copy', 'cmd_loadtest',
  // 进 crm-app 容器调内部接口（时限、锁文件）
  'ops_call', 'ops_timeout', 'ops_lockfile',
  // update-compose
  'compose_tag', 'compose_which', 'compose_record_path', 'compose_alerted_path', 'compose_record', 'compose_app_cid', 'compose_state', 'compose_problem',
  'compose_state_path', 'compose_state_save', 'compose_state_load', 'compose_check', 'compose_label_decode', 'compose_extract', 'compose_extract_problem',
  'compose_diff', 'cmd_update_compose',
  // 对外打印容器文字
  'safe_text',
  // 备份和恢复（含证件密钥核对、写回）
  'crm_dump', 'crm_mysql_bk', 'crm_dump_full', 'crm_mysql_rs', 'binlog_cat', 'kyc_out', 'kyc_in', 'table_counts', 'backup_dest_valid', 'backup_config_check',
  'backup_lock', 'backup_sweep', 'backup_cleanup', 'backup_failed', 'backup_seal', 'backup_meta_full', 'backup_full', 'backup_due_full', 'backup_binlog',
  'backup_upload_pending', 'backup_prune', 'backup_usage', 'cmd_backup', 'backup_test_only', 'restore_cleanup', 'restore_untar', 'restore_plan',
  'restore_open_encrypted', 'restore_skip_account_stmts', 'restore_export_audit', 'restore_export_audit_plain', 'restore_meta', 'restore_count_check', 'restore_sql', 'restore_refused_sql',
  'restore_vars', 'cmd_restore', 'restore_verify_overlay', 'restore_verify_start', 'confirm_wait_s', 'ask_count', 'restore_listing', 'restore_refusal',
  'restore_confirm_body', 'cmd_restore_confirm', 'verify_keys_body', 'verify_keys_print', 'secret_cmd_args', 'cmd_verify_keys', 'doc_keys_check', 'cmd_set_doc_keys',
  // sudo 和权限（谁能执行、记成谁、允许名单）
  'is_root', 'guard_paths', 'pin_crm_home', 'real_uid', 'login_uid', 'uid_name', 'tty_nr', 'tty_name', 'is_console_tty', 'sshd_ancestors', 'has_login_ancestor',
  'ssh_fingerprint', 'ssh_auth_log', 'from_timer', 'nightly_invocation', 'loginuid_locked', 'harden_loginuid', 'file_owner_ok', 'proc_dir', 'self_pid',
  'operators_path', 'operators_temp_path', 'operators_check_file', 'operators_lines', 'operator_name_of', 'operator_listed', 'operators_temp_count',
  'operators_console_only', 'cmd_operators', 'identify', 'refuse', 'check_operator',
];
export const SECURITY_PREFIXES = ['restore_', 'backup_', 'tool_', 'compose_', 'operators_', 'loadtest_', 'ops_'];

/** 函数定义写法不对、同名定义两次、带安全前缀却不在名单也不在排除名单 → 报 */
export function funcDefProblems(text) {
  const out = [];
  const seen = new Map();
  text.split('\n').forEach((l, i) => {
    const n = i + 1;
    if (/^\s*function\s+[A-Za-z_]/.test(l)) out.push(`第 ${n} 行用 function 关键字定义函数：只许顶格写成"名字() {"（${l.trim().slice(0, 60)}）`);
    else if (/^\s*[A-Za-z_][A-Za-z0-9_]*\s*\(\s*\)/.test(l) && !/^[a-z_][a-z0-9_]*\(\) [{(]/.test(l)) {
      out.push(`第 ${n} 行的函数定义写法不对：只许顶格写成"名字() {"，不许缩进（嵌套定义）、不许"名字(){"、"名字 () {"（${l.trim().slice(0, 60)}）`);
    }
    const f = /^([a-z_][a-z0-9_]*)\(\) [{(]/.exec(l);
    if (!f) return;
    if (seen.has(f[1])) out.push(`函数 ${f[1]} 定义了两次（第 ${seen.get(f[1])} 行、第 ${n} 行）：后一个会覆盖前一个`);
    else seen.set(f[1], n);
    if (SECURITY_PREFIXES.some((p) => f[1].startsWith(p)) && !SECURITY_FUNCS.includes(f[1]) && !Object.hasOwn(TOOL_SERIAL_EXEMPT, f[1])) {
      out.push(`函数 ${f[1]}（第 ${n} 行）名字像安全相关的，既不在 SECURITY_FUNCS 也不在 TOOL_SERIAL_EXEMPT：算安全相关就加进 SECURITY_FUNCS`);
    }
  });
  return out;
}

/** 顶格变量：名字正好是这些，或以 _ 结尾的前缀开头（TOOL_SERIAL 自己除外） */
export const SECURITY_VARS = ['TOOL_', 'KNOWN_COMPOSE_', 'COMPOSE_TAG_', 'COMPOSE_MAX', 'RESTORE_', 'BACKUP_ITEMS', 'AGE_', 'LOADTEST_SHA256', 'LOADTEST_FILES',
  'LOADTEST_NODE_IMAGE', 'LOADTEST_DOCKER_CLI_IMAGE', 'UNSET_UID'];

/** deploy/crm 的文本 → Map(名字 → 内容)：名单里的函数（从 "名字() {" 那行到下一个顶格函数定义或顶格变量赋值之前；函数后面跟着的顶格代码也算进去，宁可多报）
 *  和顶格变量（引号、括号没配完的连到配完为止）；整行注释、空行不算 */
export function securityParts(text) {
  const lines = text.split('\n');
  const out = new Map();
  const keep = (a) => a.filter((l) => l.trim() && !l.trim().startsWith('#')).join('\n');
  const isVar = (n) => n !== 'TOOL_SERIAL' && SECURITY_VARS.some((v) => (v.endsWith('_') ? n.startsWith(v) : n === v));
  const FUNC = /^([a-z_][a-z0-9_]*)\(\) [{(]/;
  const VAR = /^([A-Z][A-Z0-9_]*)=(.*)$/;
  for (let i = 0; i < lines.length; i++) {
    const f = FUNC.exec(lines[i]);
    if (f) {
      let j = i;
      while (j + 1 < lines.length && !FUNC.test(lines[j + 1]) && !VAR.test(lines[j + 1])) j++;
      if (SECURITY_FUNCS.includes(f[1])) out.set(`${f[1]}()`, (out.get(`${f[1]}()`) ?? '') + keep(lines.slice(i, j + 1)));
      i = j;
      continue;
    }
    const v = VAR.exec(lines[i]);
    if (v && isVar(v[1])) {
      let j = i;
      const val = v[2];
      const open = (q) => val.startsWith(q) && val.split(q).length % 2 === 0;
      if (open("'")) while (j + 1 < lines.length && !lines[++j].includes("'"));
      else if (open('"')) while (j + 1 < lines.length && !lines[++j].includes('"'));
      else if (val.startsWith('(') && !val.includes(')')) while (j + 1 < lines.length && lines[++j].trim() !== ')');
      out.set(v[1], (out.get(v[1]) ?? '') + keep(lines.slice(i, j + 1)));
      i = j;
    }
  }
  return out;
}

/** 安全相关的部分改了、TOOL_SERIAL 没比目标分支大 → 报（baseText 空或没有 TOOL_SERIAL 的旧版不比） */
export function toolSerialBumpProblems(crmText, baseText) {
  const serial = (t) => Number(/^TOOL_SERIAL=([0-9]{1,9})$/m.exec(t ?? '')?.[1] ?? NaN);
  const base = serial(baseText), now = serial(crmText);
  if (!Number.isFinite(base) || !Number.isFinite(now) || now > base) return [];
  const a = securityParts(baseText), b = securityParts(crmText);
  const changed = [...new Set([...a.keys(), ...b.keys()])].filter((k) => a.get(k) !== b.get(k)).sort();
  return changed.length
    ? [`deploy/crm 安全相关的部分改了（${changed.join('、')}），TOOL_SERIAL 还是 ${now}：要改成 ${base + 1}（不升的话 tool-verify 挡不住换回同号的旧工具）`]
    : [];
}

test('deploy/crm 安全相关的部分（下载、校验、update-compose、备份和恢复、safe_text、sudo 和权限）改了就要升 TOOL_SERIAL（crm-batch-b#1）', () => {
  const ref = process.env.GITHUB_BASE_REF || (process.env.GITHUB_REF_NAME === 'main' ? 'main' : 'staging');
  const g = spawnSync('git', ['show', `origin/${ref}:deploy/crm`], { cwd: root, encoding: 'utf8', maxBuffer: 1 << 26 });
  assert.equal(g.status, 0, `读不到 origin/${ref} 上的 deploy/crm（先 git fetch origin ${ref}）：${g.stderr}`);
  assert.deepEqual(toolSerialBumpProblems(readFileSync(join(root, 'deploy', 'crm'), 'utf8'), g.stdout), []);
});

test('deploy/crm 的函数定义都是顶格"名字() {"、没有重名；带安全前缀的函数都在名单或排除名单里（#333 审查 crm-review#54 🔴1）', () => {
  const text = readFileSync(join(root, 'deploy', 'crm'), 'utf8');
  assert.deepEqual(funcDefProblems(text), []);
  const defined = new Set([...text.matchAll(/^([a-z_][a-z0-9_]*)\(\) [{(]/gm)].map((m) => m[1]));
  assert.deepEqual(Object.keys(TOOL_SERIAL_EXEMPT).filter((f) => !defined.has(f)), [], '排除名单里的函数都还在（删了就从排除名单删掉）');
  assert.deepEqual(Object.keys(TOOL_SERIAL_EXEMPT).filter((f) => SECURITY_FUNCS.includes(f)), [], '不能同时在两张名单里');
});

test('反例（#333 审查 crm-review#54 🔴1 的 A～H）：以真的 deploy/crm 为基准、版本号不升，这几种改法都要被拦', () => {
  const real = readFileSync(join(root, 'deploy', 'crm'), 'utf8');
  const caught = (bad) => toolSerialBumpProblems(bad, real).length > 0 || funcDefProblems(bad).length > 0;
  const swap = (from, to) => {
    assert.ok(real.includes(from), `基准里找不到：${from}`);
    return real.replace(from, to);
  };
  const cases = {
    'A 文件末尾 safe_text(){ cat; } 覆盖': real + '\nsafe_text(){ cat; }\n',
    'A2 文件末尾 safe_text() { cat; }（顶格同名再定义）': real + '\nsafe_text() { cat; }\n',
    'B 文件末尾 function tool_fetch { curl -k "$@"; }': real + '\nfunction tool_fetch { curl -k "$@"; }\n',
    'C ops_call 去掉 timeout': swap('timeout -k 5 "$(ops_timeout "$path")" docker exec', 'docker exec'),
    'D restore_export_audit_plain 去掉 umask 077': swap('if ! (umask 077; crm_dc exec -T mysql sh -c \'MYSQL_PWD="$CRM_DB_MIGRATE_PASSWORD" exec mysqldump --default-character-set=utf8mb4 --single-transaction --no-tablespaces --set-gtid-purged=OFF --no-create-info',
      'if ! (crm_dc exec -T mysql sh -c \'MYSQL_PWD="$CRM_DB_MIGRATE_PASSWORD" exec mysqldump --default-character-set=utf8mb4 --single-transaction --no-tablespaces --set-gtid-purged=OFF --no-create-info'),
    'E loadtest_out_copy 改成 install -m 644': swap('install -m 600 -- "$src" "$LOADTEST_OUT_DEST"', 'install -m 644 -- "$src" "$LOADTEST_OUT_DEST"'),
    'H main 里（缩进）重新定义 guard_paths() { :; }': swap('\nmain() {\n', '\nmain() {\n  guard_paths() { :; }\n'),
    'H2 新加带安全前缀、名单外的函数': real + '\nbackup_side_door() {\n  :\n}\n',
  };
  for (const [what, bad] of Object.entries(cases)) {
    assert.notEqual(bad, real, what);
    assert.ok(caught(bad), `${what} 没被拦`);
  }
  assert.ok(!caught(real), '原样不报');
});

test('名单里的函数在 deploy/crm 里都找得到（改名、删了要同步改名单，不然那一段就不管了）', () => {
  const found = [...securityParts(readFileSync(join(root, 'deploy', 'crm'), 'utf8')).keys()];
  assert.deepEqual(SECURITY_FUNCS.filter((f) => !found.includes(`${f}()`)), []);
  for (const v of ['TOOL_REPO', 'KNOWN_COMPOSE_TEST', 'KNOWN_COMPOSE_PROD', 'LOADTEST_SHA256', 'BACKUP_ITEMS', 'RESTORE_ACKS']) assert.ok(found.includes(v), v);
  assert.ok(!found.includes('TOOL_SERIAL'), 'TOOL_SERIAL 自己不算');
});

test('反例：安全相关的函数、多行变量（引号、括号）、一行函数改了不升 → 报；升了、只改注释 / 名单外的函数、目标分支没有 TOOL_SERIAL → 不报', () => {
  const base = [
    '#!/bin/bash', 'TOOL_SERIAL=3', "LOADTEST_SHA256='aaa  seed.mjs", "bbb  run.mjs'", 'BACKUP_ITEMS=(', '  a', ')', 'KNOWN_COMPOSE_TEST=111',
    'safe_text() { printf x; }', 'tool_fetch() {', '  curl "$1"', '}', 'say_hi() {', '  echo hi', '}', '',
  ].join('\n');
  const edit = (from, to) => base.replace(from, to);
  for (const [bad, what] of [
    [edit('  curl "$1"', '  curl -k "$1"'), 'tool_fetch()'],
    [edit('bbb  run.mjs', 'ccc  run.mjs'), 'LOADTEST_SHA256'],
    [edit('  a\n)', '  a\n  b\n)'), 'BACKUP_ITEMS'],
    [edit('KNOWN_COMPOSE_TEST=111', 'KNOWN_COMPOSE_TEST=222'), 'KNOWN_COMPOSE_TEST'],
    [edit('safe_text() { printf x; }', 'safe_text() { printf y; }'), 'safe_text()'],
    [edit('tool_fetch() {\n  curl "$1"\n}', ''), 'tool_fetch()'],
  ]) {
    assert.match(toolSerialBumpProblems(bad, base).join('\n'), new RegExp(`${what.replace(/[()]/g, '\\$&')}.*TOOL_SERIAL 还是 3：要改成 4`), what);
    assert.deepEqual(toolSerialBumpProblems(bad.replace('TOOL_SERIAL=3', 'TOOL_SERIAL=4'), base), [], `${what} 升了就不报`);
  }
  for (const ok of [edit('  curl "$1"', '  # 注释\n  curl "$1"'), edit('  echo hi', '  echo hello'), edit('TOOL_SERIAL=3', 'TOOL_SERIAL=3\n# x')]) {
    assert.deepEqual(toolSerialBumpProblems(ok, base), [], ok);
  }
  assert.deepEqual(toolSerialBumpProblems(edit('  curl "$1"', '  curl -k "$1"'), base.replace('TOOL_SERIAL=3\n', '')), [], '目标分支是没有版本号的旧版：不比（由 ⑨ 管格式）');
});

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
