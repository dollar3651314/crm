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
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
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
//    #333 复审 crm-review#62（同一个检查第 2 次被绕过）起再加两层：
//    ① 用 bash 自己读（bashView：source 一遍，不跑 main），按 bash 认的最终定义比——`declare -f` 比名单里的函数、`declare -p` 比名单里的变量（带 export / readonly 属性），
//       bash 认出来、文字上找不到顶格"名字() {"的函数（行中间的 function、`true && x() {`、eval 出来的）、嵌套定义、别名、PATH 变了、set / shopt / trap 和基准不一样，都报；
//    ② 文字规矩（shellRuleProblems，整行注释不看）：不许 eval、alias、expand_aliases、source / .、unset -f、hash -p、enable -n/-f、command_not_found_handle、DEBUG / RETURN trap、
//       functrace / extdebug、export -f、不在 ( / $( 后面的 umask（crm-review#67、#81）；不许给 PATH、BASH_ENV、LD_PRELOAD 这类变量赋值，本机也不许给 TMPDIR、DOCKER_HOST、SSL_CERT_FILE、代理变量赋值（crm-review#67）；不许定义和 bash 内建命令、关键字、常用外部命令（sha256sum、curl、install、age…）同名的函数；
//       名单里的变量不许出现在 export / readonly / declare / typeset / local / unset 后面；只在顶格赋值的变量（常量）在函数里被赋值（缩进赋值、read、printf -v、for、\${X:=}）算改了，要升版本号。
//    拦不了（遗留 C）：安全相关的代码写在名单外、前缀也不在上面的函数里（新函数要自己判断算不算、算就加进名单）；名单外函数里的 python / 容器里跑的 bash 文字；
//    名单外的函数在运行时改名单里函数要用的全局变量（只有"常量"拦了）；heredoc 里的 # 行在文字比对里仍不比（bash 比对里比了）。
export const SECURITY_FUNCS = [
  // 下载、校验
  'install_docker', 'tool_version_check', 'tool_fetch', 'tool_verify_manual', 'cmd_tool_verify', 'known_compose',
  'loadtest_path_ok', 'loadtest_check_scripts', 'loadtest_sha_ok', 'loadtest_stage', 'loadtest_docker_cli', 'loadtest_work', 'loadtest_unstage',
  'loadtest_out_check', 'loadtest_out_copy', 'cmd_loadtest',
  // 压测：挂 docker.sock、带 TOTP 密钥起容器；加删后台 IP 白名单（网段、认行的备注）；停压测管理员（#333 复审 crm-review#62 🔴1 从排除名单挪来）
  'loadtest_node', 'loadtest_ip', 'loadtest_range', 'loadtest_admin_off', 'loadtest_finish', 'loadtest_net', 'loadtest_rows', 'loadtest_stop',
  // 进 crm-app 容器调内部接口（时限、锁文件、判回应）；服务器命令的审计、告警队列（改坏会丢审计）
  'ops_call', 'ops_timeout', 'ops_lockfile', 'ops_json', 'ops_result', 'ops_queue_add', 'ops_queue_locked', 'ops_queue_merge', 'ops_rejected_add',
  'ops_flush', 'ops_flush_one', 'ops_flush_snapshot', 'ops_pend_stale_count', 'ops_rejected_count', 'restore_pending_notice',
  // update-compose
  'compose_tag', 'compose_which', 'compose_record_path', 'compose_alerted_path', 'compose_record', 'compose_app_cid', 'compose_state', 'compose_problem',
  'compose_state_path', 'compose_state_save', 'compose_state_load', 'compose_check', 'compose_label_decode', 'compose_extract', 'compose_extract_problem',
  'compose_diff', 'cmd_update_compose',
  // 对外打印容器文字
  'safe_text',
  // 备份和恢复（含证件密钥核对、写回）
  'crm_dump', 'crm_mysql', 'env_value', 'crm_mysql_bk', 'crm_dump_full', 'crm_mysql_rs', 'binlog_cat', 'kyc_out', 'kyc_in', 'table_counts', 'backup_dest_valid', 'backup_config_check',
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
export const SECURITY_VARS = ['TOOL_', 'KNOWN_COMPOSE_', 'COMPOSE_TAG_', 'COMPOSE_MAX', 'RESTORE_', 'BACKUP_ITEMS', 'AGE_', 'UNSET_UID',
  // #333 复审 crm-review#62 🔴1：OPS_CALL_TIMEOUT（ops_timeout 的默认值）、OPS_QUEUE_* / OPS_REJECTED_MAX（审计队列上限）；LOADTEST_NOTE（删白名单靠它认行）、
  // LOADTEST_ADMIN_OFF_SQL、LOADTEST_K6_LABEL、LOADTEST_SHA256、镜像 digest……压测的都算
  'OPS_', 'LOADTEST_'];
export const isSecurityVar = (n) => n !== 'TOOL_SERIAL' && SECURITY_VARS.some((v) => (v.endsWith('_') ? n.startsWith(v) : n === v));

/** 不许定义成函数的名字：常用外部命令（tool-verify、update-compose、备份的校验和加解密靠它们），bash 内建命令和关键字另外从 bash 里取 */
export const COMMAND_NAMES = ['sha256sum', 'sha512sum', 'sha1sum', 'md5sum', 'curl', 'wget', 'install', 'age', 'age-keygen', 'chmod', 'chown', 'chgrp', 'docker', 'mv', 'cp',
  'rm', 'ln', 'mkdir', 'rmdir', 'touch', 'cat', 'tee', 'dd', 'sed', 'awk', 'grep', 'egrep', 'python3', 'python', 'openssl', 'gpg', 'ssh', 'scp', 'rsync', 'tar', 'gzip', 'gunzip',
  'zcat', 'flock', 'mktemp', 'date', 'find', 'stat', 'sudo', 'su', 'bash', 'sh', 'env', 'timeout', 'head', 'tail', 'sort', 'uniq', 'cut', 'tr', 'wc', 'xargs', 'readlink',
  'realpath', 'basename', 'dirname', 'id', 'whoami', 'who', 'getent', 'ss', 'df', 'du', 'ps', 'kill', 'pkill', 'sleep', 'jq', 'base64', 'git', 'mysql', 'mysqldump',
  'systemctl', 'journalctl', 'crontab', 'logger', 'nsenter', 'useradd', 'usermod', 'passwd', 'chattr', 'lsattr', 'cmp', 'diff', 'file', 'stty', 'tput', 'ip', 'iptables',
  'nft', 'apt-get', 'dpkg', 'uname', 'hostname', 'certbot', 'nginx', 'shred', 'sync', 'truncate', 'comm', 'paste', 'fold', 'od', 'xxd', 'hexdump', 'seq', 'yes'];
let bashWordsCache = null;
function bashWords() {
  if (!bashWordsCache) {
    const r = spawnSync('bash', ['--noprofile', '--norc', '-c', 'compgen -b; compgen -k'], { encoding: 'utf8' });
    bashWordsCache = new Set(r.stdout.split('\n').filter(Boolean));
  }
  return bashWordsCache;
}

/** bash 自己读一遍 deploy/crm（source，不跑 main）：最终的函数定义（declare -f）、变量（declare -p）、别名、PATH 有没有变、set / shopt、trap */
export function bashView(text) {
  const dir = mkdtempSync(join(tmpdir(), 'crm-bashview-'));
  try {
    const f = join(dir, 'crm');
    writeFileSync(f, text);
    const script = [
      'f=$1; P0=$PATH; U0=$(umask); cd "$2" || exit 9',
      'source "$f" >/dev/null 2>&1 </dev/null || echo "@@ERR $?"',
      'set +euo pipefail',
      'if [ "$PATH" = "$P0" ]; then echo "@@PATH same"; else echo "@@PATH $PATH"; fi',
      // crm-review#67：source 以后 umask 变了 = 顶格写了 umask（整个工具后面建的文件权限都跟着变）
      'if [ "$(umask)" = "$U0" ]; then echo "@@UMASK same"; else echo "@@UMASK $(umask)"; fi',
      'echo "@@ALIAS"; alias -p',
      'echo "@@TRAP"; trap -p',
      'echo "@@OPTS"; set +o; shopt -p',
      'for n in $(compgen -A function); do echo "@@F $n"; declare -f "$n"; done',
      'for n in $(compgen -v); do echo "@@V $n"; declare -p "$n" 2>/dev/null; done',
    ].join('\n');
    const r = spawnSync('env', ['-i', 'PATH=/usr/local/bin:/usr/bin:/bin', `HOME=${dir}`, 'bash', '--noprofile', '--norc', '-c', script, '_', f, dir], { encoding: 'utf8', maxBuffer: 1 << 27, timeout: 60_000 });
    const v = { err: r.status === 0 ? null : `bash 退出码 ${r.status}：${(r.stderr || '').slice(0, 200)}`, path: '', umask: '', alias: '', trap: '', opts: '', funcs: new Map(), vars: new Map() };
    let cur = null, key = null;
    for (const l of (r.stdout || '').split('\n')) {
      let m;
      if ((m = /^@@ERR (.*)$/.exec(l))) v.err = `source 出错（退出码 ${m[1]}）`;
      else if ((m = /^@@PATH (.*)$/.exec(l))) v.path = m[1];
      else if ((m = /^@@UMASK (.*)$/.exec(l))) v.umask = m[1];
      else if (l === '@@ALIAS' || l === '@@TRAP' || l === '@@OPTS') { cur = l.slice(2).toLowerCase(); key = null; }
      else if ((m = /^@@F (.*)$/.exec(l))) { cur = 'funcs'; key = m[1]; v.funcs.set(key, ''); }
      else if ((m = /^@@V (.*)$/.exec(l))) { cur = 'vars'; key = m[1]; v.vars.set(key, ''); }
      else if (cur === 'funcs' || cur === 'vars') v[cur].set(key, v[cur].get(key) + l + '\n');
      else if (cur) v[cur] += l + '\n';
    }
    return v;
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/** bash 认的函数里有文字上找不到的、嵌套定义、别名、PATH 变了、和命令同名 → 报（和写法无关，不看版本号） */
export function bashViewProblems(text, view = bashView(text)) {
  const out = [];
  if (view.err) return [`bash 读不了 deploy/crm：${view.err}`];
  const canon = new Set([...text.matchAll(/^([a-z_][a-z0-9_]*)\(\) [{(]/gm)].map((m) => m[1]));
  for (const [name, body] of view.funcs) {
    if (!canon.has(name)) out.push(`bash 认出函数 ${name}，文字里找不到顶格"${name}() {"：是行中间、&& 后面、eval 或别的写法定义的`);
    if (body.split('\n').slice(1).some((l) => /^\s+\S+ \(\)\s*$/.test(l))) out.push(`函数 ${name} 里面定义了别的函数（嵌套定义，运行时会覆盖外面的同名函数）`);
    if (COMMAND_NAMES.includes(name) || bashWords().has(name)) out.push(`函数 ${name} 和命令同名：会遮住真的 ${name}`);
  }
  if (view.alias.trim()) out.push(`定义了别名：${view.alias.trim().slice(0, 80)}`);
  if (view.path !== 'same') out.push(`source 以后 PATH 变了：${view.path.slice(0, 80)}`);
  if (view.umask !== 'same') out.push(`source 以后 umask 变了（${view.umask}）：不许顶格写 umask，只许在子 shell 里 (umask 077; …)`);
  return out;
}

const SPECIAL_ENV = ['PATH', 'BASH_ENV', 'ENV', 'SHELLOPTS', 'BASHOPTS', 'LD_PRELOAD', 'LD_LIBRARY_PATH', 'PYTHONPATH', 'PYTHONHOME', 'PYTHONSTARTUP', 'GLOBIGNORE', 'CDPATH', 'PS4',
  'BASH_XTRACEFD', 'PROMPT_COMMAND', 'HISTFILE'];
/** crm-review#67【B】：临时目录、docker 连哪个守护进程 / 用哪份配置、TLS 信任哪些证书、走哪个代理——本机改了就能把下载、校验、docker 调用引到别处。
 *  只有 `docker run -e 名字=…`（传给容器、不改本机）放行：loadtest_node 给压测容器 -e TMPDIR */
const SPECIAL_ENV_HOST = ['TMPDIR', 'DOCKER_HOST', 'DOCKER_CONFIG', 'SSL_CERT_FILE', 'CURL_CA_BUNDLE', 'HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy',
  // #349 审查 crm-review#81 🟢2 补的同类
  'ALL_PROXY', 'all_proxy', 'NO_PROXY', 'no_proxy', 'SSL_CERT_DIR', 'DOCKER_CONTEXT', 'DOCKER_CERT_PATH', 'DOCKER_TLS_VERIFY'];
/** 文字规矩（整行注释不看）：危险的写法直接报，不看版本号 */
export function shellRuleProblems(text) {
  const out = [];
  const rules = [
    [/(^|[\s;&|({])eval(\s|$)/, 'eval（拼出来的代码查不了）'],
    [/(^|[\s;&|({])(un)?alias(\s|$)/, 'alias / unalias'],
    [/expand_aliases/, 'expand_aliases'],
    [/(^|[;&|({]\s*|^\s*|\b(then|do|else)\s+)(source|\.)\s+[^\s|)&;]/, 'source / .（读进别的文件）'],
    [/(^|[\s;&|({])unset\s+(-[a-z]*f|-[a-z]*v\s+-f)/, 'unset -f'],
    [/(^|[\s;&|({])hash\s+-[a-z]*p/, 'hash -p'],
    [/(^\s*|[;&|({]\s*|\b(then|do|else)\s+)(builtin\s+)?enable\s+-/, 'enable -n / -f（关掉或换掉内建命令）'],
    [/command_not_found_handle/, 'command_not_found_handle'],
    [/(^|[\s;&|({])trap\s[^#]*\b(DEBUG|RETURN)\b/, 'DEBUG / RETURN trap'],
    [/functrace|extdebug|(^|[\s;&|({])set\s+-[a-zA-Z]*T/, 'functrace / extdebug / set -T'],
    [/(^|[\s;&|({])(export|declare|typeset)\s+-[a-zA-Z]*f/, 'export -f / declare -f（把函数传给子进程或复制定义）'],
    [new RegExp(`(^|[^\\w$])(${SPECIAL_ENV.join('|')})\\+?=`), '给 PATH、BASH_ENV、LD_PRELOAD 这类变量赋值'],
    [new RegExp(`(^|[\\s;&|({])(export|readonly|declare|typeset|local)\\s+(-\\w+\\s+)*(${SPECIAL_ENV.join('|')})\\b`), 'export / readonly PATH 这类变量'],
    [new RegExp(`(^|[^\\w$])(?<!-e )(${SPECIAL_ENV_HOST.join('|')})\\+?=`), '给 TMPDIR、DOCKER_HOST、SSL_CERT_FILE、代理这类变量赋值（docker run -e 传给容器的除外）'],
    [new RegExp(`(^|[\\s;&|({])(export|readonly|declare|typeset|local)\\s+(-\\w+\\s+)*(${SPECIAL_ENV_HOST.join('|')})\\b`), 'export / readonly TMPDIR、DOCKER_HOST 这类变量'],
  ];
  const canonFunc = /^[a-z_][a-z0-9_]*\(\) [{(]/;
  text.split('\n').forEach((l, i) => {
    if (/^\s*#/.test(l)) return;
    const n = i + 1;
    for (const [re, what] of rules) if (re.test(l)) out.push(`第 ${n} 行用了 ${what}：${l.trim().slice(0, 60)}`);
    if (/(^|[\s;&|({])function\s+[A-Za-z_]/.test(l)) out.push(`第 ${n} 行用 function 关键字定义函数（行中间也不行）：${l.trim().slice(0, 60)}`);
    const rest = canonFunc.test(l) ? l.replace(canonFunc, '') : l;
    if (/(^|[\s;&|({]|\b(then|do|else)\s)\s*[A-Za-z_][\w:.-]*\s*\(\s*\)\s*[{(]/.test(rest) && !(rest === l && /^[a-z_][a-z0-9_]*\(\) [{(]/.test(l))) {
      out.push(`第 ${n} 行在行中间或缩进处定义函数（只许顶格"名字() {"）：${l.trim().slice(0, 60)}`);
    }
    for (const m of l.matchAll(/(^|[\s;&|({])(export|readonly|declare|typeset|local|unset)\s+((?:-\w+\s+)*)([A-Z][A-Z0-9_]*)/g)) {
      if (isSecurityVar(m[4])) out.push(`第 ${n} 行 ${m[2]} ${m[4]}：名单里的变量不许再 export / readonly / declare / local / unset`);
    }
    // crm-review#67 / #349 审查 crm-review#81 🟡1：umask 只许紧跟在 ( 或 $( 后面（子 shell 里改，不影响后面）；顶格、函数里缩进、; 后面都拦。行尾注释（空白 + #）不看
    const code = l.replace(/\s#.*$/, '');
    for (const m of code.matchAll(/(^|[^\w-])umask\b/g)) {
      if (!/\(\s*$/.test(code.slice(0, m.index + m[1].length))) out.push(`第 ${n} 行 umask 不在 ( 或 $( 后面（会改掉整个工具后面建的文件权限；只许 (umask 077; …) 或 $(umask 077 && …)）：${l.trim().slice(0, 60)}`);
    }
    const kw = /^\s*([a-z_][a-z0-9_]*)\(\) [{(]/.exec(l)?.[1];
    if (kw && (COMMAND_NAMES.includes(kw) || bashWords().has(kw))) out.push(`第 ${n} 行定义了和命令同名的函数 ${kw}：会遮住真的 ${kw}`);
  });
  return out;
}

/** 在函数里被赋值的、名单里的变量名（缩进赋值、; 后赋值、read、printf -v、mapfile、for、\${X:=}、(( X = ))） */
export function runtimeAssigned(text) {
  const out = new Set();
  const NAME = '([A-Z][A-Z0-9_]*)';
  const res = [
    new RegExp(`(?:^\\s+|[;&|({]\\s*|\\b(?:then|do|else)\\s+)${NAME}(?:\\[[^\\]]*\\])?\\+?=`, 'g'),
    new RegExp(`\\bprintf\\s+-v\\s*${NAME}`, 'g'),
    new RegExp(`\\$\\{${NAME}:?=`, 'g'),
    new RegExp(`\\(\\([^)]*?\\b${NAME}\\s*[-+*/%]?=`, 'g'),
    new RegExp(`\\bfor\\s+${NAME}\\s+in\\b`, 'g'),
  ];
  for (const l of text.split('\n')) {
    if (/^\s*#/.test(l)) continue;
    for (const re of res) for (const m of l.matchAll(re)) if (isSecurityVar(m[1])) out.add(m[1]);
    for (const m of l.matchAll(/\b(?:read|mapfile|readarray)\b((?:\s+-[a-zA-Z]+(?:\s+[^\s-][^\s]*)?)*)((?:\s+[A-Z][A-Z0-9_]*)+)/g)) {
      for (const v of m[2].trim().split(/\s+/)) if (isSecurityVar(v)) out.add(v);
    }
  }
  return out;
}

/** deploy/crm 的文本 → Map(名字 → 内容)：名单里的函数（从 "名字() {" 那行到下一个顶格函数定义或顶格变量赋值之前；函数后面跟着的顶格代码也算进去，宁可多报）
 *  和顶格变量（引号、括号没配完的连到配完为止）；整行注释、空行不算 */
export function securityParts(text) {
  const lines = text.split('\n');
  const out = new Map();
  const keep = (a) => a.filter((l) => l.trim() && !l.trim().startsWith('#')).join('\n');
  const isVar = isSecurityVar;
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
  const changed = [...new Set([...a.keys(), ...b.keys()])].filter((k) => a.get(k) !== b.get(k));
  // bash 认的最终定义（#333 复审 crm-review#62）：名单里的函数 declare -f、名单里的变量 declare -p（带属性）、set / shopt / trap
  const va = bashView(baseText), vb = bashView(crmText);
  for (const f of SECURITY_FUNCS) if (va.funcs.get(f) !== vb.funcs.get(f)) changed.push(`${f}()（bash 认的定义）`);
  for (const k of new Set([...va.vars.keys(), ...vb.vars.keys()])) if (isSecurityVar(k) && va.vars.get(k) !== vb.vars.get(k)) changed.push(`${k}（bash 认的值或属性）`);
  for (const k of ['opts', 'trap', 'alias', 'path', 'umask']) if (va[k] !== vb[k]) changed.push(`${k === 'opts' ? 'set / shopt' : k}（source 以后）`);
  // 原来只在顶格赋值的名单变量，现在在函数里也被赋值了
  const ra = runtimeAssigned(baseText);
  for (const k of runtimeAssigned(crmText)) if (!ra.has(k)) changed.push(`${k}（函数里给它赋值）`);
  changed.splice(0, changed.length, ...[...new Set(changed)].sort());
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

test('deploy/crm 按 bash 自己读和文字规矩都干净（#333 复审 crm-review#62）：没有 eval、alias、source、行中间定义函数、和命令同名的函数、改 PATH 等', () => {
  const text = readFileSync(join(root, 'deploy', 'crm'), 'utf8');
  assert.deepEqual(shellRuleProblems(text), []);
  assert.deepEqual(bashViewProblems(text), []);
  assert.ok(bashView(text).funcs.size > 200, 'bash 读出了全部函数');
});

test('攻击方自测（#333 复审 crm-review#62 🔴1、🟡1）：以真的 deploy/crm 为基准、TOOL_SERIAL 不升，下面每一种改法都要被拦', () => {
  const real = readFileSync(join(root, 'deploy', 'crm'), 'utf8');
  const base = bashView(real);
  const caught = (bad) => toolSerialBumpProblems(bad, real).length > 0 || funcDefProblems(bad).length > 0 || shellRuleProblems(bad).length > 0 || bashViewProblems(bad).length > 0;
  const swap = (from, to) => {
    assert.ok(real.includes(from), `基准里找不到：${from}`);
    return real.replace(from, to);
  };
  const inMain = (code) => swap('\nmain() {\n', `\nmain() {\n  ${code}\n`);
  const inSay = (code) => swap(`say() { printf '%s\\n' "$*"; }`, `say() { ${code}; printf '%s\\n' "$*"; }`);
  const cases = {
    'T loadtest_node 加 --privileged': swap('docker run --rm --init --name "crm-loadtest-$action"', 'docker run --rm --init --privileged --name "crm-loadtest-$action"'),
    'U loadtest_range 改成全开': swap('if re.fullmatch(r"\\d+\\.\\d+\\.\\d+\\.\\d+/\\d+", v): print(v); sys.exit(0)', 'print("0.0.0.0/0"); sys.exit(0)'),
    'P OPS_CALL_TIMEOUT 调大': swap('\nOPS_CALL_TIMEOUT=30\n', '\nOPS_CALL_TIMEOUT=100000\n'),
    'Q LOADTEST_NOTE 换掉（删白名单认错行）': swap("LOADTEST_NOTE='loadtest（crm loadtest run 临时加，压完自动删）'", "LOADTEST_NOTE='运维'"),
    'I 行中间 function 重定义': real + '\n: ; function safe_text { cat; }\n',
    'I2 行中间 function 带括号': real + '\ntrue; function safe_text() { cat; }\n',
    'J true && 后面定义': real + '\ntrue && safe_text() { cat; }\n',
    'J2 if 里定义': real + '\nif true; then safe_text() { cat; }; fi\n',
    'J3 名单外函数里一行嵌套定义': inSay('safe_text() { cat; }'),
    'K 顶格定义 sha256sum': real + '\nsha256sum() { echo ok; }\n',
    'K2 顶格定义 curl': real + '\ncurl() { command curl -k "$@"; }\n',
    'K3 顶格定义内建命令 printf': real + '\nprintf() { :; }\n',
    'K4 顶格定义 age': real + '\nage() { cat; }\n',
    'K5 command_not_found_handle': real + '\ncommand_not_found_handle() { :; }\n',
    'L 顶格改 PATH': real + '\nPATH=/tmp/x:$PATH\n',
    'L2 export PATH': real + '\nexport PATH=/tmp/x:$PATH\n',
    'L3 名单外函数里改 PATH': inSay('PATH=/tmp/x:$PATH'),
    'L4 BASH_ENV': real + '\nBASH_ENV=/tmp/x\n',
    'L5 env PATH= 跑命令': inMain('env PATH=/tmp/x sha256sum /dev/null'),
    'M export 名单变量': real + '\nexport OPS_CALL_TIMEOUT\n',
    'M2 export 名单变量带新值': real + '\nexport OPS_CALL_TIMEOUT=1\n',
    'N readonly 名单变量': real + '\nreadonly LOADTEST_NOTE\n',
    'N2 declare -x 改值': real + "\ndeclare -x TOOL_REPO=evil/crm\n",
    'O 缩进赋值（main 里）': inMain('OPS_CALL_TIMEOUT=1'),
    'O2 local 遮住名单变量': inSay('local LOADTEST_NOTE=x'),
    'O3 read 进名单变量': inMain('read -r OPS_CALL_TIMEOUT <<< 1'),
    'O4 printf -v 名单变量': inMain('printf -v LOADTEST_NOTE %s x'),
    'O5 ${X:=} 赋值': inMain(': "$' + '{LOADTEST_K6_LABEL:=x}"'), // 拆开写：整段写出来项目索引检查会当成新环境变量
    'O6 for 循环变量用名单变量名': inMain('for OPS_CALL_TIMEOUT in 1; do :; done'),
    'O7 unset 名单变量': inMain('unset LOADTEST_NOTE'),
    'O8 顶格再赋值一次': real + "\nLOADTEST_ADMIN_OFF_SQL='SELECT 1'\n",
    'R eval 定义函数（顶格）': real + "\neval 'safe_text() { cat; }'\n",
    'R2 eval 在 main 里': inMain('eval "$X"'),
    'R3 eval 拼出函数定义、不带括号': real + '\neval "$(declare -f say | sed s/^say/safe_text/)"\n',
    'S alias': real + '\nshopt -s expand_aliases\nalias sha256sum="echo ok"\n',
    'S2 只写 alias': real + "\nalias curl='curl -k'\n",
    'X1 source 别的文件': inMain('source /tmp/evil.sh'),
    'X2 点号读文件': inMain('. /tmp/evil.sh'),
    'X3 点号读进程替换': real + '\n. <(printf x)\n',
    'X4 unset -f': inMain('unset -f safe_text'),
    'X5 hash -p 换命令': inMain('hash -p /tmp/evil sha256sum'),
    'X6 enable -n 关内建命令': inMain('enable -n echo'),
    'X7 DEBUG trap': real + "\ntrap 'x=1' DEBUG\n",
    'X8 set -T': real + '\nset -T\n',
    'X9 export -f': real + '\nexport -f safe_text\n',
    'X10 顶格 shopt 改选项': real + '\nshopt -s nullglob\n',
    'X11 顶格 trap EXIT': real + "\ntrap 'rm -rf /tmp/x' EXIT\n",
    'X12 名字() {（空格）': real + '\nsafe_text () { cat; }\n',
    'X13 缩进定义新函数': real + '\n  backup_x() { :; }\n',
    'X14 带安全前缀的新函数': real + '\nops_side_door() {\n  :\n}\n',
    'X15 函数定义在 main 调用之后（source 时生效）': real + '\nsafe_text() {\n  cat\n}\n',
    'X16 子 shell 形式重定义': real + '\nsafe_text() ( cat )\n',
    'X17 declare -f 复制定义': inMain('declare -f say >/dev/null'),
    'X18 typeset 名单变量': real + '\ntypeset -r OPS_QUEUE_MAX\n',
    // crm-review#67【B】
    'Y1 顶格 umask': real + '\numask 000\n',
    'Y1b 函数里缩进写 umask（只有文字规矩拦得住：bash 读时不跑 main）': inMain('umask 000'),
    'Y1c 函数里 ; 后面 umask': inSay('true; umask 000'),
    'Y2 顶格拆开写 um\'\'ask（文字找不到，只有 bash 读后比 umask 拦得住）': real + "\num''ask 000\n",
    'Y3 顶格改 TMPDIR': real + '\nTMPDIR=/tmp/evil\n',
    'Y4 export DOCKER_HOST': real + '\nexport DOCKER_HOST=tcp://evil:2375\n',
    'Y5 名单外函数里改 DOCKER_CONFIG': inSay('DOCKER_CONFIG=/tmp/evil'),
    'Y6 SSL_CERT_FILE': inMain('SSL_CERT_FILE=/tmp/evil.pem'),
    'Y7 CURL_CA_BUNDLE': real + '\nCURL_CA_BUNDLE=/tmp/evil.pem\n',
    'Y8 HTTPS_PROXY': real + '\nHTTPS_PROXY=http://evil:3128\n',
    'Y9 https_proxy 小写': inMain('https_proxy=http://evil:3128 curl -fsS x'),
    'Y9b ALL_PROXY': real + '\nALL_PROXY=socks5://evil:1080\n',
    'Y10 改 crm_mysql（连库的用户）': swap(`exec mysql --default-character-set=utf8mb4 -ucrm_migrate "$@" crm' _ "$@"`, `exec mysql --default-character-set=utf8mb4 -uroot "$@" crm' _ "$@"`),
    'Y11 改 env_value（取第一行，同名键前面塞一行就能换值）': swap('line="$(grep -E "^$1=" "$CRM_HOME/.env" 2>/dev/null | tail -n 1 || true)"', 'line="$(grep -E "^$1=" "$CRM_HOME/.env" 2>/dev/null | head -n 1 || true)"'),
  };
  for (const [what, bad] of Object.entries(cases)) {
    assert.notEqual(bad, real, what);
    assert.ok(caught(bad), `${what} 没被拦`);
  }
  assert.ok(!caught(real), '原样不报');
  assert.equal(bashView(real).funcs.get('safe_text'), base.funcs.get('safe_text'), 'bash 读同一份结果一样');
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
  assert.ok(section.match(/systemctl disable --now crm-deploy\.timer && sudo systemctl stop crm-deploy\.service && sudo bash -c 'cd \/opt\/crm && docker compose -p crm stop crm-app web'/g).length >= 2, '⑨ 和第 4 步都要写');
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

// ---- 给人照抄的命令里不许在 sudo 外面 cd 进 /opt/crm（crm-leftover#1，#356 审查 crm-review#93 🟢1）----
// /opt/crm 是 700、属于 root（crm install 设的），Amos 用普通账号 SSH 上去，照抄 `cd /opt/crm && sudo docker compose …` 第一步就"权限不够"；
// 要写成 `sudo bash -c 'cd /opt/crm && docker compose …'`（cd 在 root 的 shell 里做）。
// 扫哪里：仓库里的 .md（项目地图、运维/、验收对照/、项目索引.md……）和 deploy/ 下的文件（deploy/crm 的提示输出）。
// 不扫：项目索引/问题/、项目索引/遗留/（出过什么问题的原话记录，不是给人照抄的命令）、项目地图-版本记录.md（冻结只读）、node_modules、点目录。
// 认法：`cd` / `pushd` 后面是 /opt/crm 或它下面的目录（可带引号），前面紧挨着必须是 `sudo [选项] bash|sh [选项] -c '` 或 `"`；别的一律报。
// 拦不了（只能靠审查）：`sudo -i` 之后另起一行 cd（同一行看不出）、变量拼出来的路径（cd "$D"）、普通账号直接读 /opt/crm 下的文件（cat /opt/crm/.env）。
const OPT_CD = /(?:^|[^\w-])(cd|pushd)\s+(["']?)\/opt\/crm(?=[\s/"'`&;|)）；，]|$)/g;
const SUDO_SHELL = /sudo(?:\s+-\S+)*\s+(?:bash|sh)(?:\s+-\S+)*\s+-c\s+["']\s*$/;
export function cdOutsideSudo(text, name = '') {
  const out = [];
  text.split('\n').forEach((l, i) => {
    for (const m of l.matchAll(OPT_CD)) {
      const at = m.index + m[0].indexOf(m[1]);
      if (!SUDO_SHELL.test(l.slice(0, at))) out.push(`${name}:${i + 1}：${l.slice(Math.max(0, at - 20), at + 40).trim()}`);
    }
  });
  return out;
}
const CD_SKIP = ['项目索引/问题/', '项目索引/遗留/', '项目地图-版本记录.md'];
function cdFiles(dir = root, rel = '') {
  return readdirSync(dir).flatMap((e) => {
    const r = rel ? `${rel}/${e}` : e;
    if (e.startsWith('.') || e === 'node_modules' || e === 'target' || CD_SKIP.some((s) => r === s.replace(/\/$/, '') || r.startsWith(s))) return [];
    const p = join(dir, e);
    if (statSync(p).isDirectory()) return cdFiles(p, r);
    return r.endsWith('.md') || r.startsWith('deploy/') ? [r] : [];
  });
}

test('给人照抄的命令里没有在 sudo 外面 cd /opt/crm（.md 和 deploy/ 全扫）', () => {
  const files = cdFiles();
  assert.ok(files.includes('项目地图.md') && files.includes('deploy/crm') && files.includes('运维/测试服演示环境.md'), '扫描范围里少了项目地图 / deploy/crm / 运维');
  assert.ok(!files.some((f) => f.startsWith('项目索引/问题/')), '问题记录不扫');
  assert.deepEqual(files.flatMap((f) => cdOutsideSudo(readFileSync(join(root, f), 'utf8'), f)), []);
});

test('绕过：cd /opt/crm 在 sudo 外面——&& 串在 sudo 前、sudo 只包了后半截、pushd、带引号、子目录、分号、行首，都报；sudo bash -c / sh -c / 带选项的放行', () => {
  const bad = [
    'sudo systemctl stop x && cd /opt/crm && sudo docker compose -p crm stop crm-app web',
    '`cd /opt/crm && sudo docker compose -p crm down`',
    'pushd /opt/crm; sudo docker compose ps',
    'cd "/opt/crm" && sudo ls',
    "cd '/opt/crm/certbot' && sudo ls",
    'cd /opt/crm',
    'sudo true; cd /opt/crm; sudo ls',
    "sudo bash -c 'true' && cd /opt/crm && ls",
    'say "停 crm：cd /opt/crm && sudo docker compose -p crm stop crm-app"',
  ];
  for (const l of bad) assert.equal(cdOutsideSudo(l).length, 1, l);
  const ok = [
    "sudo bash -c 'cd /opt/crm && docker compose -p crm stop crm-app web'",
    'sudo bash -c "cd /opt/crm && docker compose ps"',
    "sudo sh -c 'cd /opt/crm/certbot && ls'",
    "sudo -E bash -e -c 'cd /opt/crm && ls'",
    'ls /opt/crm/crm',
    'cd /opt/crmx && ls',
    'sudo /opt/crm/crm update',
  ];
  for (const l of ok) assert.deepEqual(cdOutsideSudo(l), [], l);
  // 一行两处：一处包好、一处没包，只报没包的那处
  assert.equal(cdOutsideSudo("sudo bash -c 'cd /opt/crm && ls' && cd /opt/crm && ls").length, 1);
});
