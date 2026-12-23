#!/usr/bin/env bash
# CI 的 backend job（和本机跑 crm-app 测试）用：在 MySQL 服务容器里用 root 建两个账号，和服务器上 deploy/compose.yml 的初始化脚本一样分开：
#   迁移账号 crm_migrate：测试库全部权限 + GRANT OPTION（Flyway 建表、建触发器，迁移跑完给运行账号按表授权）
#   运行账号 crm_app：一开始没有任何权限（迁移跑完由 crm-app 按表授权；启动时 RuntimePrivilegeCheck 查权限不许多给）
#   测试专用：迁移账号另给 performance_schema.data_lock_waits 的 SELECT，并发测试（StaffConcurrencyTest）用它看两个请求是不是都在等锁
#   （PR #13 测试审查 🟡4）；第 4 批契约 D 要按表名看谁在等锁，再给 performance_schema.data_locks 的 SELECT（同样只读、只看锁）；
#   只在 CI 和本机测试库这样建，服务器上的初始化脚本不给
# 另外打开 log_bin_trust_function_creators（服务容器不能加启动参数；原因见 deploy/compose.yml 里 mysql 的说明）。
# 先等实例稳定再动全局参数（问题索引"账号脚本在 MySQL 初始化阶段跑"第 3 次起改成机器检查，C165 ③）：官方镜像第一次起会先开一个只听 socket 的
# 临时服务做初始化，做完再重启；在临时服务上 SET GLOBAL 会随重启丢掉（迁移 V2 建触发器报 1419，全量几百条报错）。所以：
#   ① 一律走 TCP（-h127.0.0.1）连：临时服务不开 TCP，连不上就是还在初始化；连续 3 次成功才算稳定（中间断一次就重新数，盖住重启那一下）；
#      最多等 CRM_DB_WAIT_TRIES 次（默认 180，每次间隔 CRM_DB_WAIT_SLEEP 秒，默认 1），等不到直接失败、什么都不建。
#   ② 设完全局参数读回来核对，不是 1 就失败退出（容器重启过、权限不够等都会在这里露出来，不留到跑测试时才炸）。
# CI 里服务容器已过健康检查，①只多 2 秒左右。
# 用法：CRM_DB_PASSWORD=… CRM_DB_MIGRATE_PASSWORD=… scripts/ci-db-accounts.sh <mysql 容器> <库名>
# 密码只许字母和数字（CI 里每次随机生成）。
set -euo pipefail
c=${1:?mysql 容器}
db=${2:?库名}
for v in CRM_DB_PASSWORD CRM_DB_MIGRATE_PASSWORD; do
  case "${!v:-}" in '' | *[!A-Za-z0-9]*) echo "$v 只能是字母和数字" >&2; exit 1 ;; esac
done
[[ "$db" =~ ^[A-Za-z0-9_]+$ ]] || { echo "库名不合法" >&2; exit 1; }
tries=${CRM_DB_WAIT_TRIES:-180}
pause=${CRM_DB_WAIT_SLEEP:-1}
[[ "$tries" =~ ^[1-9][0-9]*$ && "$pause" =~ ^[0-9]+(\.[0-9]+)?$ ]] || { echo "CRM_DB_WAIT_TRIES / CRM_DB_WAIT_SLEEP 不合法" >&2; exit 1; }
ok=0
for ((i = 1; i <= tries; i++)); do
  if docker exec "$c" mysql -uroot -h127.0.0.1 -N -e "SELECT 1" >/dev/null 2>&1; then
    ok=$((ok + 1))
    if ((ok >= 3)); then break; fi
  else
    ok=0
  fi
  sleep "$pause"
done
if ((ok < 3)); then
  echo "MySQL 容器 $c 等了 $tries 次还没稳定（TCP 连续 3 次 SELECT 1 没成功；可能还在初始化或在反复重启），什么都没建" >&2
  exit 1
fi
docker exec -i "$c" mysql -uroot -h127.0.0.1 <<SQL
CREATE DATABASE IF NOT EXISTS \`$db\`;
CREATE USER IF NOT EXISTS 'crm_migrate'@'%' IDENTIFIED BY '$CRM_DB_MIGRATE_PASSWORD';
ALTER USER 'crm_migrate'@'%' IDENTIFIED BY '$CRM_DB_MIGRATE_PASSWORD';
GRANT ALL PRIVILEGES ON \`$db\`.* TO 'crm_migrate'@'%' WITH GRANT OPTION;
GRANT SELECT ON performance_schema.data_lock_waits TO 'crm_migrate'@'%';
GRANT SELECT ON performance_schema.data_locks TO 'crm_migrate'@'%';
GRANT SELECT ON performance_schema.metadata_locks TO 'crm_migrate'@'%';
GRANT SELECT ON performance_schema.threads TO 'crm_migrate'@'%';
CREATE USER IF NOT EXISTS 'crm_app'@'%' IDENTIFIED BY '$CRM_DB_PASSWORD';
ALTER USER 'crm_app'@'%' IDENTIFIED BY '$CRM_DB_PASSWORD';
SET GLOBAL log_bin_trust_function_creators = 1;
SQL
flag=$(docker exec "$c" mysql -uroot -h127.0.0.1 -N -e "SELECT @@global.log_bin_trust_function_creators")
if [[ "$flag" != "1" ]]; then
  echo "log_bin_trust_function_creators 读回来是 '$flag'，不是 1（实例可能刚重启过），停下" >&2
  exit 1
fi
echo "已建迁移账号 crm_migrate、运行账号 crm_app（库 $db），log_bin_trust_function_creators 已核对是 1"
