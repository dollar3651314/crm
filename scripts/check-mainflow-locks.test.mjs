import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { lockingSubcommands, directCalls, invokers, sourceOrder, libProblems, checkRepo, tokenize } from './check-mainflow-locks.mjs';

const CRM_SRC = readFileSync('deploy/crm', 'utf8');
const SUBS = lockingSubcommands(CRM_SRC);
const HEAD = 'set -euo pipefail\nsource "$(dirname "$0")/mainflow-lock.sh"\nHOME_DIR=/opt/crm\nCRM="sudo $HOME_DIR/crm"\n';
const AS_OP = `as_operator() { sudo bash -c 'source /opt/crm/crm; check_operator() { :; }; main "$@"' _ "$@"; }\n`;
const TTY = `crm_tty() {\n  local out=$1; shift\n  sudo python3 -I - "$out" "$@" <<'PY'\nscript = 'source /opt/crm/crm; main "$@"'\nprint("restore")\nPY\n}\n`;
const calls = (src) => directCalls(src, SUBS).map((c) => `${c.via} ${c.sub}`);

test('真仓库通过；从 deploy/crm 自动取到的拿锁子命令是 backup、prune-images（crm-ops#1 加）、restore、rollback、update、update-compose（crm-a-batch#3#7 加）', () => {
  const { subs, problems } = checkRepo(process.cwd());
  assert.deepEqual(problems, []);
  assert.deepEqual(subs, ['backup', 'prune-images', 'restore', 'rollback', 'update', 'update-compose']);
});

test('拿锁子命令跟着 deploy/crm 变：新函数经一层调用拿锁 → 它的子命令自动进来；注释里提到 deploy_lock 不算', () => {
  const src = `deploy_lock() { :; }\nhelper() {\n  deploy_lock || exit 1\n}\ncmd_new() {\n  helper\n}\ncmd_other() {\n  # 不调 deploy_lock\n  :\n}\nmain() {\n  case "$1" in\n    new-thing) shift; cmd_new "$@" ;;\n    other) shift; cmd_other "$@" ;;\n  esac\n}\n`;
  assert.deepEqual(lockingSubcommands(src), ['new-thing']);
});

test('经 lock_retry 的都不报：$CRM、as_operator、crm_tty、$(…) 里、管道前、if 里', () => {
  const src = HEAD + AS_OP + TTY + [
    'lock_retry $CRM update | tee /tmp/x',
    'out=$(lock_retry $CRM update)',
    'x="$(lock_retry $CRM update)"',
    'if lock_retry as_operator rollback --operator CI --confirm; then :; fi',
    'set +e; lock_retry crm_tty /tmp/o "$K" restore f --operator CI; rc=$?; set -e',
    '$CRM operators list',
    'sudo deploy/crm install --production',
    'step "⑥ sudo crm rollback --operator CI：先看计划"',
    'grep -q \'crm update\' /tmp/x',
  ].join('\n');
  assert.deepEqual(calls(src), []);
  assert.equal(sourceOrder(src), null);
});

test('绕过：直接调（#196 那种 crm_tty … restore、deploy-mainflow 的 $CRM update、as_operator rollback）都报，报出行号和子命令', () => {
  const src = HEAD + AS_OP + TTY + 'crm_tty /tmp/o "$K" restore f --operator CI\n$CRM update | tee /tmp/x\nif as_operator rollback --operator CI --confirm; then :; fi\n';
  assert.deepEqual(calls(src), ['crm_tty restore', '$CRM update', 'as_operator rollback']);
  assert.deepEqual(directCalls(src, SUBS).map((c) => c.line), [13, 14, 15]); // 前面 HEAD 4 行 + as_operator 1 行 + crm_tty 7 行（heredoc 的行也数）
});

test('绕过：换个调法——${CRM}、sudo /opt/crm/crm、deploy/crm、命令开头的 crm、$(…) 里、"$(…)" 里、管道后面、&& 后面', () => {
  for (const line of ['${CRM} restore f', 'sudo /opt/crm/crm backup', 'sudo deploy/crm rollback --confirm', 'crm update', 'out=$($CRM update)', 'x="$($CRM update)"', 'echo y | $CRM restore f', 'true && $CRM update']) {
    assert.equal(calls(HEAD + line + '\n').length, 1, line);
  }
});

test('绕过：自己包一层（f() { $CRM "$@"; } 再 f restore；g() { as_operator "$@"; } 再 g rollback）、bash -c 里直接调', () => {
  assert.deepEqual(calls(HEAD + 'f() { $CRM "$@"; }\nf restore x\n'), ['f restore']);
  assert.deepEqual(calls(HEAD + AS_OP + 'g() { as_operator "$@"; }\ng rollback --confirm\n'), ['g rollback']);
  assert.deepEqual(calls(HEAD + "sudo bash -c '/opt/crm/crm restore f'\n"), ['/opt/crm/crm restore']);
  // source 别处的 crm 再调 main "$@"（看不到 crm 路径）也算调 crm
  assert.deepEqual(calls(HEAD + `op2() { sudo bash -c 'source "$F"; main "$@"' _ "$@"; }\nop2 restore x\n`), ['op2 restore']);
  // 套在 "$( … $( … ) … )" 里
  assert.deepEqual(calls(HEAD + 'x="$(echo $(date) && $CRM update)"\n'), ['$CRM update']);
  // 函数体里把子命令写死也报（在函数体那一行）
  assert.deepEqual(calls(HEAD + 'h() { $CRM update; }\nh\n'), ['$CRM update']);
});

test('绕过：数组变量 "${X[@]}" / ${X[*]}、declare / typeset / local -r 赋值（#199 审查 🟡A）', () => {
  assert.deepEqual(calls('C=(sudo /opt/crm/crm)\n"${C[@]}" restore f\n${C[*]} update\n'), ['${C[@]} restore', '${C[*]} update']);
  for (const decl of ['declare', 'declare -r', 'typeset', 'local -r', 'readonly']) {
    assert.deepEqual(calls(`${decl} C2="sudo /opt/crm/crm"\n$C2 rollback --confirm\n`), ['$C2 rollback'], decl);
  }
  // 数组经 lock_retry 照样不报
  assert.deepEqual(calls('C=(sudo /opt/crm/crm)\nlock_retry "${C[@]}" restore f\n'), []);
});

test('绕过：包一层的函数用 "${@}"、$@、$*、"$*" 转发参数，或 main "${@}"（#199 审查 🟡A）', () => {
  for (const fwd of ['"${@}"', '$@', '$*', '"$*"', '${*}']) {
    assert.deepEqual(calls(HEAD + `f() { $CRM ${fwd}; }\nf restore x\n`), ['f restore'], fwd);
    assert.deepEqual(calls(HEAD + `op3() { sudo bash -c 'source "$F"; main ${fwd}' _ ${fwd}; }\nop3 update\n`), ['op3 update'], fwd);
  }
});

test('绕过：deploy/crm 的 main 把拿锁子命令写成多行 case 分支，照样认出来（#199 审查 🟡A）', () => {
  const src = 'backup_lock() { :; }\ncmd_x() {\n  backup_lock\n}\ncmd_y() {\n  :\n}\nmain() {\n  case "$1" in\n    multi-x)\n      shift\n      cmd_x "$@"\n      ;;\n    y | yy)\n      cmd_y\n      ;;\n    one) shift; cmd_x "$@" ;;\n  esac\n}\n';
  assert.deepEqual(lockingSubcommands(src), ['multi-x', 'one']);
});

test('sudo 是透明前缀：lock_retry sudo /opt/crm/crm …、lock_retry sudo -E $CRM … 不报；没有 lock_retry 的 sudo -E /opt/crm/crm 照报（#199 审查 🟡B）', () => {
  assert.deepEqual(calls(HEAD + 'lock_retry sudo /opt/crm/crm restore f\nlock_retry sudo -E $CRM update\nlock_retry sudo sudo /opt/crm/crm backup\n'), []);
  assert.deepEqual(calls(HEAD + 'sudo -E /opt/crm/crm restore f\necho lock_retry; sudo /opt/crm/crm update\n'), ['/opt/crm/crm restore', '/opt/crm/crm update']);
});

test('绕过：lock_retry 写在字符串里、写在注释里、写在别的词后面都不算经过封装', () => {
  assert.equal(calls(HEAD + 'echo "lock_retry" $CRM update\n').length, 1);
  assert.equal(calls(HEAD + '$CRM update # lock_retry\n').length, 1);
  assert.equal(calls(HEAD + 'lock_retry echo; $CRM update\n').length, 1);
});

test('绕过：用了 lock_retry 却没 source、source 写在调用之后（#198 第一版 command not found）', () => {
  assert.match(sourceOrder('set -e\nlock_retry $CRM update\n'), /没有顶格 source/);
  assert.match(sourceOrder('set -e\nlock_retry $CRM update\nsource "$(dirname "$0")/mainflow-lock.sh"\n'), /第 2 行用了 lock_retry.*第 3 行/);
  assert.equal(sourceOrder('set -e\n# lock_retry 只在注释里\n'), null);
});

test('绕过：mainflow-lock.sh 的重试文字和 deploy/crm 的拒绝文字对不上、没定义 lock_retry、没有 LOCK_BUSY_PATTERNS', () => {
  const lib = readFileSync('scripts/mainflow-lock.sh', 'utf8');
  assert.deepEqual(libProblems(lib, CRM_SRC), []);
  assert.match(libProblems(lib.replace("'部署锁被占'", "'部署锁忙'"), CRM_SRC).join('\n'), /"部署锁忙" 在 deploy\/crm 里找不到/);
  assert.match(libProblems(lib, CRM_SRC.replaceAll('备份和恢复互斥', '备份恢复不能同时')).join('\n'), /"备份和恢复互斥" 在 deploy\/crm 里找不到/);
  assert.match(libProblems(lib.replace('lock_retry() {', 'retry_x() {'), CRM_SRC).join('\n'), /没有定义 lock_retry/);
  assert.match(libProblems(lib.replace(/^LOCK_BUSY_PATTERNS=.*$/m, ''), CRM_SRC).join('\n'), /没有 LOCK_BUSY_PATTERNS/);
});

test('认 crm 的写法：HOME_DIR=/opt/crm 是目录不算；crm_tty（heredoc 里的 main "$@"）、as_operator（bash -c 里的 main "$@"）算；heredoc 内容不扫', () => {
  const inv = invokers(HEAD + AS_OP + TTY);
  assert.deepEqual([...inv.vars], ['CRM']);
  assert.deepEqual([...inv.funcs].sort(), ['as_operator', 'crm_tty']);
  assert.deepEqual(calls(HEAD + TTY), []);
  assert.deepEqual(calls(HEAD + "cat > /tmp/n <<'EOF'\n照手册执行 sudo /opt/crm/crm restore 备份文件\nEOF\n"), []);
  // heredoc 后面的命令照样扫、行号对
  assert.deepEqual(directCalls(HEAD + 'cat <<EOF\nx\nEOF\n$CRM update\n', SUBS).map((c) => c.line), [8]);
  // 分词：引号、$'…'、续行
  const t = tokenize("a 'b c' $'d\\ne' \\\n f").filter((x) => x.sep === undefined).map((x) => x.w);
  assert.deepEqual(t, ['a', 'b c', 'd\ne', 'f']);
});
