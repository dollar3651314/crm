#!/usr/bin/env bash
# CI 的 backend job（和本机跑 crm-app 测试）用：在 MySQL 服务容器里用 root 建两个账号，和服务器上 deploy/compose.yml 的初始化脚本一样分开：
#   迁移账号 crm_migrate：测试库全部权限 + GRANT OPTION（Flyway 建表、建触发器，迁移跑完给运行账号按表授权）
#   运行账号 crm_app：一开始没有任何权限（迁移跑完由 crm-app 按表授权；启动时 RuntimePrivilegeCheck 查权限不许多给）
#   测试专用：迁移账号另给 performance_schema.data_lock_waits 的 SELECT，并发测试（StaffConcurrencyTest）用它看两个请求是不是都在等锁
#   （PR #13 测试审查 🟡4）；第 4 批契约 D 要按表名看谁在等锁，再给 performance_schema.data_locks 的 SELECT（同样只读、只看锁）；
#   只在 CI 和本机测试库这样建，服务器上的初始化脚本不给
# 另外打开 log_bin_trust_function_creators（服务容器不能加启动参数；原因见 deploy/compose.yml 里 mysql 的说明）。
# 用法：CRM_DB_PASSWORD=… CRM_DB_MIGRATE_PASSWORD=… scripts/ci-db-accounts.sh <mysql 容器> <库名>
# 密码只许字母和数字（CI 里每次随机生成）。
set -euo pipefail
c=${1:?mysql 容器}
db=${2:?库名}
for v in CRM_DB_PASSWORD CRM_DB_MIGRATE_PASSWORD; do
  case "${!v:-}" in '' | *[!A-Za-z0-9]*) echo "$v 只能是字母和数字" >&2; exit 1 ;; esac
done
[[ "$db" =~ ^[A-Za-z0-9_]+$ ]] || { echo "库名不合法" >&2; exit 1; }
docker exec -i "$c" mysql -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`$db\`;
CREATE USER IF NOT EXISTS 'crm_migrate'@'%' IDENTIFIED BY '$CRM_DB_MIGRATE_PASSWORD';
ALTER USER 'crm_migrate'@'%' IDENTIFIED BY '$CRM_DB_MIGRATE_PASSWORD';
GRANT ALL PRIVILEGES ON \`$db\`.* TO 'crm_migrate'@'%' WITH GRANT OPTION;
GRANT SELECT ON performance_schema.data_lock_waits TO 'crm_migrate'@'%';
GRANT SELECT ON performance_schema.data_locks TO 'crm_migrate'@'%';
CREATE USER IF NOT EXISTS 'crm_app'@'%' IDENTIFIED BY '$CRM_DB_PASSWORD';
ALTER USER 'crm_app'@'%' IDENTIFIED BY '$CRM_DB_PASSWORD';
SET GLOBAL log_bin_trust_function_creators = 1;
SQL
echo "已建迁移账号 crm_migrate、运行账号 crm_app（库 $db）"
