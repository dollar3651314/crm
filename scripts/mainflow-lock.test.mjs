// scripts/mainflow-lock.sh 的 lock_retry（crm-mainflow-locks-check#1；#198 审查 🟡B：最后一次失败后不再 sleep）
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';

/** 按 plan 依次让假命令返回：ok / lock（拒、退出码 1）/ skip（"跳过：部署锁被占"、退出码 0）/ bk（标准错误里"备份和恢复互斥"）/ key（别的失败、退出码 4） */
function run(plan) {
  const script = `set -euo pipefail
source scripts/mainflow-lock.sh
LOCK_RETRY_SLEEP=7
C=$(mktemp); echo 0 > "$C"; slept=0
sleep() { slept=$((slept + 1)); }
fake() {
  local i r; i=$(( $(cat "$C") + 1 )); echo "$i" > "$C"; r=$(cut -d, -f"$i" <<< "$PLAN") # fake 在管道里（子 shell）跑，次数记在文件里
  case $r in
    ok) echo 好了 ;; lock) echo '拒绝：部署锁被占（…）'; return 1 ;; skip) echo '跳过：部署锁被占（…）' ;;
    bk) echo 'crm backup 正在执行（备份和恢复互斥）' >&2; return 1 ;; key) echo 解不开; return 4 ;;
  esac
}
O=$(mktemp); rc=0; lock_retry fake > "$O" || rc=$?
echo "rc=$rc calls=$(cat "$C") slept=$slept"; tail -n 1 "$O"; rm -f -- "$O" "$C"`;
  const r = spawnSync('bash', ['-c', script], { env: { ...process.env, PLAN: plan.join(',') }, encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  return r.stdout.trim().split('\n');
}

test('不被锁挡：成功、别的失败都原样返回退出码，不重试、不等', () => {
  assert.deepEqual(run(['ok']), ['rc=0 calls=1 slept=0', '好了']);
  assert.deepEqual(run(['key', 'ok']), ['rc=4 calls=1 slept=0', '解不开']);
});

test('被锁挡住（拒绝、crm update 的"跳过"退出码 0、标准错误里的备份锁）→ 隔一会儿重试，之后成功就是成功', () => {
  assert.deepEqual(run(['lock', 'ok']), ['rc=0 calls=2 slept=1', '好了']);
  assert.deepEqual(run(['skip', 'lock', 'ok']), ['rc=0 calls=3 slept=2', '好了']);
  assert.deepEqual(run(['bk', 'ok']), ['rc=0 calls=2 slept=1', '好了']);
  assert.deepEqual(run(['lock', 'key']), ['rc=4 calls=2 slept=1', '解不开']);
});

test('试满 3 次还被锁 → 退出码非 0（"跳过"的 0 也改成 1），最后一次之后不再等（#198 审查 🟡B）', () => {
  assert.deepEqual(run(['lock', 'lock', 'lock', 'ok']), ['rc=1 calls=3 slept=2', '（试了 3 次都被锁挡住）']);
  assert.deepEqual(run(['skip', 'skip', 'skip']), ['rc=1 calls=3 slept=2', '（试了 3 次都被锁挡住）']);
});
