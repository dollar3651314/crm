#!/usr/bin/env bash
# 生产机备份主流程演示（第 8 批 B8-2，C166）：接在 scripts/deploy-mainflow.sh 后面，用它装好、跑着的那套生产编排，照 Amos 的顺序真跑一遍
#   ① setup 已填 age 公钥和异地目的地（deploy-mainflow.sh 的 setup 那一步）→ ② crm-backup.timer 到点（这里直接 systemctl start crm-backup.service）
#   → ③ 产出加密的全量包（库 + 证件卷）→ ④ 传到配置的目的地 → 再过一小时只传 binlog → ⑤ crm restore 用离线私钥解开、回放 binlog、恢复成功
# 只在 CI 里跑（会停、起 crm 的容器、覆盖 crm 库），本机和服务器上都不要跑。
#
# 和真生产机不一样的地方：
#   - 私钥：真生产机上没有私钥，Amos 从密码管理器粘贴。这里 deploy-mainflow.sh 在 CI 的临时目录（$RUNNER_TEMP，不在 /opt/crm 里）生成一对假密钥，
#     setup 填的是它的公钥；恢复时由伪终端把私钥"粘贴"进隐藏输入。最后核对 /opt/crm 和屏幕输出里都没有私钥
#   - 异地目的地：Q2 没定、不买存储，用本机另一个目录 /srv/crm-offsite 假装（CRM_BACKUP_DEST 就是"挂到本机的目录"）
#   - 定时器：不等到每小时第 7 分钟，直接 systemctl start crm-backup.service（同一个单元、同一条命令）
#   - 执行人核对：同 deploy-mainflow.sh，只把 check_operator 换成放行（照样 identify），其余原样执行装好的 /opt/crm/crm
set -euo pipefail
[ "${CI:-}" = true ] || { echo "只在 CI 里跑（会覆盖 crm 库）"; exit 2; }

HOME_DIR=/opt/crm
DEST=/srv/crm-offsite
KEYFILE="${RUNNER_TEMP:-/tmp}/mainflow-amos.agekey"
step() { printf '\n==== %s\n' "$*"; }
fail() { printf '备份主流程失败：%s\n' "$*"; exit 1; }
app_healthy() { [ "$(docker inspect -f '{{.State.Health.Status}}' crm-crm-app-1 2>/dev/null || true)" = healthy ]; }
# 用迁移账号查 crm 库（密码只在 mysql 容器的环境变量里）
q() { docker exec -i crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_MIGRATE_PASSWORD" exec mysql -N -B -ucrm_migrate crm' <<<"$1"; }
probe_count() { q "SELECT COUNT(*) FROM sys_param WHERE param_key = 'mainflow.probe.$1';"; }
probe_add() { q "INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES ('mainflow.probe.$1', '1', UTC_TIMESTAMP(3), NULL);"; }
kyc_probe() { docker exec crm-crm-app-1 cat /var/lib/crm/kyc/mainflow-probe.enc 2>/dev/null || true; }
queue_empty() { sudo test ! -s "$HOME_DIR/.ops-queue" || { sudo cat "$HOME_DIR/.ops-queue"; fail "还有告警 / 审计没报进 crm-app"; }; }

# 在伪终端里执行装好的 crm（执行人核对放行），按顺序回答以全角冒号结尾的提示；输出照打。$1 存输出的文件，$2 回答（一行一个），其余是 crm 的参数
crm_tty() {
  local out=$1 answers=$2; shift 2
  sudo python3 -I - "$out" "$answers" "$@" <<'PY'
import os, pty, select, sys, time
out_path, answers, args = sys.argv[1], sys.argv[2].split("\n"), sys.argv[3:]
script = 'source /opt/crm/crm; check_operator() { identify; say "（CI：执行人核对放行，登录身份 $id_path）"; }; main "$@"'
pid, fd = pty.fork()
if pid == 0:
    os.execvp("bash", ["bash", "-c", script, "_"] + args)
out, i, end = b"", 0, time.time() + 900
while time.time() < end:
    r, _, _ = select.select([fd], [], [], 1)
    if not r:
        continue
    try:
        chunk = os.read(fd, 4096)
    except OSError:
        break
    if not chunk:
        break
    out += chunk
    sys.stdout.write(chunk.decode("utf-8", "replace")); sys.stdout.flush()
    if i < len(answers) and out.rstrip(b" ").endswith("：".encode()):
        time.sleep(0.5)
        os.write(fd, answers[i].encode() + b"\r")
        i += 1
_, st = os.waitpid(pid, 0)
open(out_path, "wb").write(out)
sys.exit(os.waitstatus_to_exitcode(st))
PY
}

KEY="$(grep '^AGE-SECRET-KEY-1' "$KEYFILE")"
[ -n "$KEY" ] || fail "没有 deploy-mainflow.sh 生成的假私钥"

step "① 备份配置：setup 填了公钥和目的地；定时器开着；私钥不在服务器上"
sudo grep -qE '^CRM_BACKUP_AGE_RECIPIENT=age1[0-9a-z]{58}$' "$HOME_DIR/.env" || fail ".env 里没有 age 公钥"
sudo grep -qx "CRM_BACKUP_DEST=$DEST" "$HOME_DIR/.env" || fail ".env 里的异地目的地不对"
systemctl is-active --quiet crm-backup.timer || fail "crm-backup.timer 没开"
# 往下由本脚本按步骤触发备份：先停定时器，免得它在每小时第 7 分钟自己跑一次（#195 第二次 CI e2e 红：00:07:00 定时器抢在"准备"之前做了当天的全量，
# 本脚本那次 systemctl start 就只传 binlog，恢复用的全量里没有假证件 →"证件卷没回来"）。定时器已经跑过的，清掉它留下的包和进度，第一次手动触发才是全量
sudo systemctl stop crm-backup.timer
# oneshot 服务跑的时候是 activating（is-active 判不出来），按 ActiveState 判（#195 审查 🟡D）
backup_busy() { case "$(systemctl show -p ActiveState --value crm-backup.service)" in active | activating | deactivating | reloading) return 0 ;; *) return 1 ;; esac; }
for _ in $(seq 1 60); do backup_busy || break; sleep 2; done
if backup_busy; then fail "定时器触发的那次备份 2 分钟还没跑完"; fi
sudo rm -f "$HOME_DIR/backups/.last-full" "$HOME_DIR/backups/.binlog-shipped"
for d in "$HOME_DIR/backups" "$DEST"; do
  if sudo test -d "$d"; then sudo find "$d" -maxdepth 1 -name 'crm-*.tar.age' -delete; fi # 定时器还没跑过时目录还不在
done
command -v age >/dev/null && command -v mysqlbinlog >/dev/null || fail "install --production 没装好 age / mysqlbinlog"
# 按私钥的完整形状找（工具和提示文字里本来就有 "AGE-SECRET-KEY-1 开头" 这几个字，只搜前缀会误报）
KEY_SHAPE='AGE-SECRET-KEY-1[02-9AC-HJ-NP-Z]{58}'
if sudo grep -rqsE "$KEY_SHAPE" "$HOME_DIR"; then fail "/opt/crm 里有私钥"; fi

step "备份账号 crm_backup 只读（#166 复审 🔴1）：能读、能切 binlog；删、改、插、删表一律 1142 被拒"
bkq() { docker exec -i crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_BACKUP_PASSWORD" exec mysql -N -B -ucrm_backup crm' <<<"$1"; }
[ "$(bkq 'SELECT COUNT(*) > 0 FROM audit_log;')" = 1 ] || fail "crm_backup 读不了 audit_log"
bkq 'FLUSH BINARY LOGS;' || fail "crm_backup 切不了 binlog"
for w in 'DELETE FROM audit_log WHERE id > 0;' "UPDATE audit_log SET reason = 'x' WHERE id > 0;" "INSERT INTO sys_param (param_key, param_value, updated_at) VALUES ('mainflow.bk', '1', UTC_TIMESTAMP(3));" 'DROP TABLE sys_param;'; do
  if out="$(bkq "$w" 2>&1)"; then fail "crm_backup 能写库：$w"; fi
  [[ "$out" == *"ERROR 1142"* ]] || fail "crm_backup 写库没有按权限被拒（$w）：$out"
done
echo "✓ crm_backup 读、切 binlog 可以；DELETE / UPDATE / INSERT / DROP 都 1142 被拒"

step "迁移账号 crm_migrate 关不了 binlog（#166 复审 🟡A：它的密码在 crm-app 环境变量里）：SET sql_log_bin=0 报 1227；能关的只有恢复账号 crm_restore"
if out="$(q 'SET sql_log_bin = 0;' 2>&1)"; then fail "crm_migrate 能关 binlog（写库可以不进 binlog）"; fi
[[ "$out" == *"ERROR 1227"* ]] || fail "crm_migrate 关 binlog 没有按权限被拒：$out"
app_vars="$(docker exec crm-crm-app-1 sh -c 'env | cut -d= -f1')" || fail "读不了 crm-app 的变量名"
if grep -qxE 'CRM_DB_(RESTORE|BACKUP)_PASSWORD' <<<"$app_vars"; then fail "crm-app 容器里有恢复 / 备份账号的密码变量"; fi
rsq() { docker exec -i crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_RESTORE_PASSWORD" exec mysql -N -B -ucrm_restore crm' <<<"$1"; }
[ "$(rsq 'SET sql_log_bin = 0; SELECT 1;')" = 1 ] || fail "crm_restore 关不了 binlog（回放 binlog 要用）"
echo "✓ crm_migrate SET sql_log_bin=0 报 1227；crm-app 里没有恢复 / 备份账号的变量；crm_restore 可以"

step "恢复账号 crm_restore 只碰 crm 库（#179 复审）：建别的库 1044、读写 mysql.* / 别的库 1142、建 / 改 / 删账号 1227、授权 1044，一律被拒"
restore_denied=(
  '1044|CREATE DATABASE crm_restore_probe;'
  '1142|SELECT COUNT(*) FROM sys.sys_config;'
  '1142|SELECT COUNT(*) FROM mysql.user;'
  "1142|UPDATE mysql.db SET Select_priv = 'Y' WHERE 1 = 0;"
  '1142|CREATE TABLE mysql.restore_probe (id INT);'
  "1227|CREATE USER 'restore_probe'@'%' IDENTIFIED BY 'x';"
  "1227|ALTER USER 'crm'@'%' ACCOUNT LOCK;"
  "1044|GRANT SELECT ON crm.* TO 'crm'@'%';"
)
for d in "${restore_denied[@]}"; do
  code="${d%%|*}" w="${d#*|}"
  if out="$(rsq "$w" 2>&1)"; then fail "crm_restore 能做不该做的事：$w"; fi
  [[ "$out" == *"ERROR $code"* ]] || fail "crm_restore 没有按权限被拒（要 $code，$w）：$out"
done
echo "✓ crm_restore 建别的库 1044、读写 mysql.* / sys 1142、建 / 改账号 1227、授权 1044，都被拒"

step "准备：库里写一行 A、证件卷里放一个假证件"
probe_add a
docker exec crm-crm-app-1 sh -c 'printf "%s" "%PDF-mainflow-probe" > /var/lib/crm/kyc/mainflow-probe.enc'

step "②③④ 定时器到点（第一次：全量）：加密包写到本机，再传到 $DEST"
sudo systemctl start crm-backup.service || { sudo journalctl -u crm-backup.service --no-pager -n 60; fail "crm-backup.service 失败"; }
sudo journalctl -u crm-backup.service --no-pager -n 20
FULL="$(sudo ls "$HOME_DIR/backups" | grep -E '^crm-full-[0-9]{8}T[0-9]{6}Z\.tar\.age$' | tail -n 1)" || true
[ -n "$FULL" ] || fail "本机没有全量包"
sudo cmp "$HOME_DIR/backups/$FULL" "$DEST/$FULL" || fail "异地那份和本机不一样"
for s in sys_param audit_log 'CREATE TABLE' '%PDF' mainflow; do
  if sudo grep -qa -- "$s" "$DEST/$FULL"; then fail "加密包里搜得到明文：$s"; fi
done
echo "✓ 全量 $FULL：本机、异地各一份，搜不到明文"

step "再过一小时（第二次：只传 binlog）：中间写 B、重启一次 crm-app，记下时刻 T，再写 C"
probe_add b
# crm-restore-grant#1：全量之后、恢复点 T 之前重启一次 crm-app，确定性地让 binlog 里有 RuntimeGrants 启动时发的 GRANT / REVOKE
# （生产上 crm update 换镜像、回滚都会重启；以前靠碰巧，回放时恢复账号没有 GRANT OPTION 会 1142）
docker restart crm-crm-app-1 >/dev/null
for _ in $(seq 1 60); do app_healthy && break; sleep 5; done
app_healthy || fail "重启后 crm-app 5 分钟内没健康"
sleep 2; T="$(date -u '+%Y-%m-%d %H:%M:%S')"; sleep 2
probe_add c
sudo systemctl start crm-backup.service || { sudo journalctl -u crm-backup.service --no-pager -n 60; fail "crm-backup.service（binlog）失败"; }
BL="$(sudo ls "$DEST" | grep -E '^crm-binlog-[0-9]{8}T[0-9]{6}Z\.tar\.age$' | tail -n 1)" || true
[ -n "$BL" ] || fail "异地没有 binlog 包"
[ "$(sudo ls "$HOME_DIR/backups" | grep -cE '^crm-full-')" = 1 ] || fail "第二次不该再做全量"
echo "✓ binlog 包 $BL"

step "出事：A、B、C 和假证件都没了"
q "DELETE FROM sys_param WHERE param_key LIKE 'mainflow.probe.%';"
docker exec crm-crm-app-1 rm -f /var/lib/crm/kyc/mainflow-probe.enc
[ "$(probe_count a)" = 0 ] || fail "没删掉"

# 拿锁的命令统一走这里（crm-restore-lock-flaky#1）：被"部署锁被占"（每分钟的自动更新正拿着，几秒就放）或"备份和恢复互斥"（备份定时器正在跑）拒了，
# 隔 30 秒重试，最多 3 次；别的结果（成功、解不开、确认不对……）原样返回退出码，断言照旧由调用处做。$1 存输出的文件，$2 回答，其余是 crm 的参数
crm_tty_locked() {
  local out=$1 n rc; shift
  for n in 1 2 3; do
    rc=0; crm_tty "$out" "$@" || rc=$?
    [ "$rc" != 0 ] && grep -qE '部署锁被占|备份和恢复互斥' "$out" || return "$rc"
    echo "（第 $n 次被锁挡住，30 秒后重试）"
    sleep 30
  done
  return "$rc"
}
step "⑤-0 用错的私钥恢复 → 解不开、库不动、应用照常"
WRONG="$(age-keygen 2>/dev/null | grep '^AGE-SECRET-KEY-1')"
set +e; crm_tty_locked /tmp/mainflow-restore0.txt "$WRONG" restore "$DEST/$FULL" --operator CI --production; rc=$?; set -e
[ "$rc" = 1 ] || fail "错私钥应退出码 1（实际 $rc）"
grep -q '解不开：私钥不对' /tmp/mainflow-restore0.txt || fail "错私钥没说解不开"
[ "$(probe_count a)" = 0 ] && app_healthy || fail "错私钥时库或应用被动了"
sudo test ! -e "$HOME_DIR/.restoring" || fail "错私钥留下了恢复记号"

restore_ok() { # $1 输出文件，其余是 restore 的参数
  local out=$1; shift
  crm_tty_locked "$out" "$KEY"$'\n'"确认恢复生产"$'\n'"旧实例已停止" restore "$@" --operator CI --production
}
step "⑤ crm restore（离线私钥，--until T）：回放 binlog 到 T 为止 → A、B 回来，C 不回来；证件卷回来"
restore_ok /tmp/mainflow-restore1.txt "$DEST/$FULL" --until "$T" || fail "恢复（--until）失败"
grep -qE '回放时跳过 [1-9][0-9]* 条账号 / 授权语句' /tmp/mainflow-restore1.txt || fail "binlog 里应有 crm-app 重启时的 GRANT，回放时应跳过（没看到跳过的条数）"
[ "$(probe_count a)" = 1 ] && [ "$(probe_count b)" = 1 ] || fail "A、B 没回来（A=$(probe_count a) B=$(probe_count b)）"
[ "$(probe_count c)" = 0 ] || fail "--until $T 之后的 C 也回来了"
[ "$(kyc_probe)" = '%PDF-mainflow-probe' ] || fail "证件卷没回来"
[ "$(q 'SELECT pending FROM restore_state WHERE id = 1;')" = 1 ] || fail "restore.pending 不是真"
grep -q "已恢复到 .* UTC 的备份" /tmp/mainflow-restore1.txt || fail "没打恢复点"
echo "✓ 回放到 $T：A、B 在，C 不在；证件卷回来了"

step "⑤ 再恢复一次（不带 --until）：binlog 全部回放 → C 也回来"
restore_ok /tmp/mainflow-restore2.txt "$DEST/$FULL" || fail "恢复失败"
for p in a b c; do [ "$(probe_count "$p")" = 1 ] || fail "$p 没回来"; done
app_healthy || fail "恢复后 crm-app 不健康"
echo "✓ 回放全部 binlog：A、B、C 都在"

step "Q9：每次恢复前的审计表导出都加密留存、传了异地；私钥哪里都没留下"
[ "$(sudo ls "$DEST" | grep -cE '^audit-before-restore-[0-9]{8}T[0-9]{6}Z\.sql\.gz\.age$')" -ge 2 ] || fail "异地没有恢复前的审计导出"
AUD="$(sudo ls "$DEST" | grep -E '^audit-before-restore-' | tail -n 1)"
if sudo grep -qa 'audit_log' "$DEST/$AUD"; then fail "审计导出不是加密的"; fi
sudo cat "$DEST/$AUD" | age -d -i "$KEYFILE" | gzip -dc | grep -c 'INSERT INTO `audit_log`' >/dev/null || fail "审计导出用私钥解不开或是空的"
if sudo grep -rqsE "$KEY_SHAPE" "$HOME_DIR" /dev/shm; then fail "私钥落盘了"; fi
for f in /tmp/mainflow-restore0.txt /tmp/mainflow-restore1.txt /tmp/mainflow-restore2.txt; do
  if grep -qE "$KEY_SHAPE" "$f"; then fail "屏幕上出现了私钥（$f）"; fi
done
[ -z "$(sudo find "$HOME_DIR/backups" -maxdepth 1 \( -name '.restore-*' -o -name '.stage-*' \))" ] || fail "留下了解开的明文临时目录"
queue_empty

echo
echo "备份主流程通过：setup 填公钥 → 定时器全量（加密、传异地）→ binlog → 错私钥解不开 → 离线私钥恢复（--until / 全部回放）、证件卷回来、审计先导出加密"
