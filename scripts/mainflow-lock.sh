# shellcheck shell=bash
# 主流程脚本（scripts/*.sh）里会拿部署锁 / 备份锁的 crm 子命令统一经 lock_retry 调用（crm-mainflow-locks-check#1；
# scripts/check-mainflow-locks.mjs 检查：直接调就报）。来历：项目索引问题索引"定时器和主流程抢锁"第 2 次——
# 每分钟的自动更新（crm-deploy.timer 的 crm update）、每小时的备份定时器会拿同一把锁，主流程那一步撞上就被拒（锁的设计是不等、提示稍后再执行）。
# 用法：source 本文件后 lock_retry <命令…>（命令可以是 $CRM 子命令、as_operator、crm_tty 这类封装）。
#   输出照打（标准输出 + 标准错误合到标准输出），输出里有 LOCK_BUSY_PATTERNS 任一条（不管退出码：crm update 被锁时是"跳过"、退出码 0）
#   就隔 LOCK_RETRY_SLEEP 秒再试，最多 LOCK_RETRY_TIMES 次；试满还被锁 → 退出码非 0（原来是 0 的给 1）。别的结果原样返回退出码，断言由调用处做。
LOCK_BUSY_PATTERNS=('部署锁被占' '备份和恢复互斥')
LOCK_RETRY_TIMES=${LOCK_RETRY_TIMES:-3}
LOCK_RETRY_SLEEP=${LOCK_RETRY_SLEEP:-30}
lock_retry() {
  local n=1 rc out rcf pat busy
  out="$(mktemp)"; rcf="$(mktemp)"
  while :; do
    { rc=0; "$@" 2>&1 || rc=$?; echo "$rc" > "$rcf"; } | tee "$out"
    rc="$(cat "$rcf")"
    busy=0
    for pat in "${LOCK_BUSY_PATTERNS[@]}"; do grep -qF -- "$pat" "$out" && busy=1; done
    if [ "$busy" = 0 ]; then rm -f -- "$out" "$rcf"; return "$rc"; fi
    if [ "$n" -ge "$LOCK_RETRY_TIMES" ]; then
      rm -f -- "$out" "$rcf"
      echo "（试了 $n 次都被锁挡住）"
      [ "$rc" = 0 ] && return 1
      return "$rc"
    fi
    echo "（第 $n 次被锁挡住，${LOCK_RETRY_SLEEP} 秒后重试）"
    sleep "$LOCK_RETRY_SLEEP"
    n=$((n + 1))
  done
}
