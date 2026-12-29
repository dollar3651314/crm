#!/usr/bin/env bash
# CI 专用（crm-demo-env#1）：对 CI 里起好的整套（compose 项目 crm）真跑一次 `crm demo-seed`，把打印出的账号密码先遮住再打出来，
# 另存一份给 e2e/demo 的 Playwright 用例（JSON，权限 600，只在这台一次性虚拟机的 RUNNER_TEMP 里）。
# 和服务器上不一样的地方只有一处：执行人核对放行（CI 的虚拟机既不是 SSH 登录、也不是控制台终端，真核对一定拒绝；
# 真核对、生产机拒绝都在 deploy/crm.test.mjs 测），做法同 scripts/deploy-mainflow.sh 的 as_operator。别的逻辑（生产判断、灌数、取结果）原样执行。
# crm-demo-env#3：先演一次"灌到一半断了"——灌到第 12 个客户（Lim Wei Jie，和测试服上那次断的位置一样）时把 Redis 容器暂停 75 秒，
# 灌数程序的退避重试用完后失败（crm demo-seed 退出 1、提示 --resume）；再执行 `crm demo-seed --resume` 接着灌完，后面的 e2e/demo 用接着灌打印的新密码登录
# （ploy 等前 10 个客户是第一次注册、接着灌时经"忘记密码"重设的，演示管理员是重置后重新激活的）。
# 用法：scripts/demo-seed-ci.sh <整套的 .env> <输出 JSON>；退出码同 crm demo-seed
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
env_file=$1 out_json=$2
home="$(mktemp -d "${RUNNER_TEMP:-/tmp}/crm-demo-home.XXXXXX")"
cp "$root/deploy/compose.yml" "$home/compose.yml"
install -m 600 "$env_file" "$home/.env"
log="$home/demo-seed.txt"
seed() {
  (umask 077; bash -c 'source "$1"; CRM_HOME="$2"; check_operator() { identify; say "（CI：执行人核对放行，登录身份 $id_path；真核对见 deploy/crm.test.mjs）"; }; shift 2; main "$@"' \
    _ "$root/deploy/crm" "$home" demo-seed --operator CI --confirm "$@")
}
# ① 第一次：灌到第 12 个客户时暂停 Redis 75 秒，应失败（退出 1），提示怎么接着灌
first="$home/demo-seed-first.txt"
seed > "$first" 2>&1 &
pid=$!
for _ in $(seq 1 600); do
  curl -fsS http://127.0.0.1:8095/sim/demo/seed 2>/dev/null | grep -q '注册客户：Lim Wei Jie' && break
  kill -0 "$pid" 2>/dev/null || break
  sleep 1
done
docker pause crm-redis-1 >/dev/null
sleep 75
docker unpause crm-redis-1 >/dev/null
set +e
wait "$pid"
rc=$?
set -e
cat "$first"
if [ "$rc" != 1 ] || ! grep -q '接着灌就执行 sudo crm demo-seed --operator CI --resume --confirm' "$first" || grep -q '密码：' "$first"; then
  echo "第一次灌数应该在 Redis 暂停时失败（退出 1）、提示 --resume、不打印密码；实际退出 $rc"; exit 1
fi
# 退避重试本身在 mt5-sim 的 DemoSeederTest 里核对；这里暂停落在哪个请求上不固定（多数落在发验证码上，进度里会有"crm 一时忙"），只核对失败了、能接着灌
# ② 接着灌
set +e
seed --resume > "$log" 2>&1
rc=$?
set -e
# 先遮再打印：两个密码、2FA 密钥（GitHub 的 ::add-mask:: 只对之后的输出生效）
while IFS= read -r v; do [ -n "$v" ] && echo "::add-mask::$v"; done < <(sed -n 's/^  密码：//p; s/^  2FA 密钥.*：//p' "$log")
cat "$log"
[ "$rc" = 0 ] || exit "$rc"
grep -Eq '接着灌：已有的客户 (1[0-9]|2[0-4]) 个没重注册' "$log" || { echo "接着灌应跳过第一次已注册的客户（至少 10 个）"; exit 1; }
(umask 077; python3 - "$log" "$home" > "$out_json" <<'PY'
import json, re, sys
text = open(sys.argv[1], encoding="utf-8").read().splitlines()
pw = [l.split("密码：", 1)[1] for l in text if l.startswith("  密码：")]
key = [re.sub(r"^  2FA 密钥.*：", "", l) for l in text if l.startswith("  2FA 密钥")]
mail = [l.split("邮箱：", 1)[1] for l in text if l.startswith("  邮箱：")]
customers = []
for l in text:
    m = re.match(r"^  (\S+@demo\.example\.test)\s+(.+?)\s{2,}(C[0-9A-Z]+)\s+(.+)$", l)
    if m: customers.append({"email": m.group(1), "name": m.group(2).strip(), "customerNo": m.group(3), "state": m.group(4)})
assert len(pw) == 2 and len(key) == 1 and len(mail) == 1 and len(customers) == 24, (len(pw), len(key), len(mail), len(customers))
print(json.dumps({"adminEmail": mail[0], "adminPassword": pw[0], "adminTotpKey": key[0], "customerPassword": pw[1], "customers": customers, "crmHome": sys.argv[2]}, ensure_ascii=False))
PY
)
echo "演示账号另存到 $out_json（给 e2e/demo 用）"
