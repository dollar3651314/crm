#!/usr/bin/env bash
# 生产机主流程演示（第 8 批 B8-1，C166）：在 CI 的一次性 Ubuntu 虚拟机上，照 Amos 在空机器上的顺序真跑一遍
#   ① sudo crm install --production → ② sudo crm setup（中文向导，隐藏输入）→ ③ 定时器的 crm update 拉镜像、第一次启动
#   → ④ sudo crm operators list → ⑤ 再发一版、定时器换上 → ⑥ sudo crm rollback --confirm 回到上一版 → ⑦ sudo crm update --resume 回到最新版
#   → ⑦b 编排文件跟上镜像：发一版编排改过的 → 告警一次、update-compose --check 报旧 → 旧工具 update-compose 拒 → 换上带新编排校验值的工具 → sudo crm update-compose --confirm 换上（crm-a-batch#3#7；crm-compose-gate#5）
#   → ⑧ sudo crm admin-ip → ⑨ sudo crm loadtest seed / run（上线前压测）→ crm admin-init 建首位超管 → 之后压测按已上线拒
# 只在 CI 里跑（会写 /opt/crm、/etc/systemd、开 crm 的定时器、装 auditd 锁 loginuid、占 80 / 443），本机和服务器上都不要跑。
#
# 和真生产机不一样的地方（都是 CI 做不到或不该做的，逐条写在这里，审查看得见）：
#   - 镜像：生产机拉 ghcr.io/dollar3651314/crm-*:production；这里起一个本机镜像仓库（127.0.0.1:5000），把这次 CI 构建的 crm-*:local
#     加一层"版本号"标签推进去当 production 标签，.env 里的三个镜像变量改指它（install 写的模板值本身由 deploy/crm.test.mjs 核对）
#     生产只认的仓库前缀（PROD_IMAGE_REGISTRY，写死在 crm 脚本里、不从 .env 读）在装好的 /opt/crm/crm 里改成本机仓库，只改那一行
#   - 外部密钥：setup 里输的全是假值（.invalid 域名、写明 fake 的字符串），不连真 MT5、TopUP、Resend、Healthchecks；
#     发信服务器另外改成 smtp.mainflow.invalid（CRM_SMTP_HOST，不是 setup 的项），免得拿假钥匙去连 Resend
#   - 执行人核对：CI 的虚拟机既不是 SSH 登录、也不是控制台终端，真核对一定拒绝（deploy/crm.test.mjs 测了每条路）。
#     rollback、update --resume、update-compose 这几步 source 装好的 /opt/crm/crm、只把 check_operator 换成放行再调 main，别的逻辑原样执行
#   - 证书：没有 Let's Encrypt，web 的 80 只回答证书验证、别的回 503（健康检查照常通过），443 不验
#   - 对外端口（crm-ci-443#1）：runner 上 80 / 443 被别的进程占着时（#172、#177 见过 outbound-proxy 占 443），crm update 按约定不替别人停、
#     不启动。这里先探 80 / 443，被占就打印占用进程，挑一对空闲高端口，只改装好的 /opt/crm/compose.public.yml 两行映射（改成 127.0.0.1:<高端口>，过得了 B8-5 的对外端口核对）和 /opt/crm/crm 里
#     port_holders 查的端口（scripts/ci-web-ports.sh，scripts/ci-web-ports.test.mjs 测过）；仓库里的模板、生产机"只开 80 / 443"的检查都不动
set -euo pipefail
# 拿部署锁 / 备份锁的 crm 子命令一律经 lock_retry（被锁挡住隔 30 秒重试；scripts/check-mainflow-locks.mjs 检查）
source "$(dirname "$0")/mainflow-lock.sh"
[ "${CI:-}" = true ] || { echo "只在 CI 里跑（会改整台机器）"; exit 2; }

REG=127.0.0.1:5000
HOME_DIR=/opt/crm
CRM="sudo $HOME_DIR/crm"
REGISTRY_IMAGE='registry:2@sha256:a3d8aaa63ed8681a604f1dea0aa03f100d5895b6a58ace528858a7b332415373'
step() { printf '\n==== %s\n' "$*"; }
fail() { printf '主流程失败：%s\n' "$*"; exit 1; }

# 推一版：每个应用镜像加一层带版本号标签的镜像（record_release 从 org.opencontainers.image.revision 读版本号），推成 production 标签
# 编排文件标签同 ci.yml 的 image job（crm-a-batch#3#7，只在 crm-app 上）：生产那一份默认取仓库里的 deploy/compose.prod.yml，COMPOSE_PROD_SRC 可换成改过的一份
compose_label_lines() {
  local prod="${COMPOSE_PROD_SRC:-deploy/compose.prod.yml}"
  printf 'LABEL app.crm.deploy-compose.sha256="%s" app.crm.deploy-compose.gzb64="%s"\n' "$(sha256sum deploy/compose.yml | cut -d' ' -f1)" "$(gzip -9nc deploy/compose.yml | base64 -w0)"
  printf 'LABEL app.crm.deploy-compose-prod.sha256="%s" app.crm.deploy-compose-prod.gzb64="%s"\n' "$(sha256sum "$prod" | cut -d' ' -f1)" "$(gzip -9nc "$prod" | base64 -w0)"
}
publish() { # $1 版本号（7 位十六进制）
  local s
  for s in crm-app crm-mt-gateway crm-web; do
    # 工具校验值标签同 ci.yml 的 image job（crm update 拿它比对 /opt/crm/crm）
    { printf 'FROM %s:local\nLABEL org.opencontainers.image.revision=%s app.crm.deploy-tool.sha256=%s\n' "$s" "$1" "$(sha256sum deploy/crm | cut -d' ' -f1)"
      if [ "$s" = crm-app ]; then compose_label_lines; fi; } | docker build -q -t "$REG/$s:production" - >/dev/null
    docker push -q "$REG/$s:production" >/dev/null
  done
  echo "已推 $1 → $REG/crm-*:production"
}
running_rev() {
  local cid
  cid="$(docker ps -q --filter label=com.docker.compose.project=crm --filter label=com.docker.compose.service=crm-app | sed -n 1p)"
  [ -n "$cid" ] || return 0
  docker image inspect -f '{{index .Config.Labels "org.opencontainers.image.revision"}}' "$(docker container inspect -f '{{.Image}}' "$cid")" 2>/dev/null || true
}
app_healthy() { [ "$(docker inspect -f '{{.State.Health.Status}}' crm-crm-app-1 2>/dev/null || true)" = healthy ]; }
wait_for() { # $1 秒数，$2 说明，其余是判断命令
  local limit=$1 what=$2 t=0; shift 2
  until "$@"; do
    t=$((t + 10)); [ "$t" -le "$limit" ] || { sudo journalctl -u crm-deploy.service --no-pager -n 80 || true; fail "$limit 秒内没等到：$what"; }
    sleep 10
  done
  echo "✓ $what（约 $t 秒）"
}
releases() { sudo cat "$HOME_DIR/.releases" 2>/dev/null | wc -l; }
# 给 wait_for 用的判断：每次调用时重新读（把 $(releases) 直接写在 wait_for 的参数里，只在调用那一刻展开一次，第一次 CI 就卡在这里）
releases_at_least() { [ "$(releases)" -ge "$1" ]; }
rev_is() { [ "$(running_rev)" = "$1" ]; }

# #248 起主流程在单独的 prod-mainflow job 里跑，前面没有 e2e 的整套，这三行正常什么都不删；留着兜底（这台机器上万一有 compose 项目名 crm 的残留，
# 生产编排起不来）。只按项目名 crm 认；不用 docker compose：它要先解析必填变量（#248 审查 🟡5：原来写的"拆掉前面 e2e 起的整套"已过时）
step "准备：清掉 compose 项目名 crm 的残留（单独的 job 里正常没有）"
docker ps -aq --filter label=com.docker.compose.project=crm | xargs -r docker rm -f -v >/dev/null
docker volume ls -q --filter label=com.docker.compose.project=crm | xargs -r docker volume rm >/dev/null
docker network ls -q --filter label=com.docker.compose.project=crm | xargs -r docker network rm >/dev/null
step "准备：本机镜像仓库 + 第一版（1111111）"
docker run -d --name crm-mainflow-registry -p 127.0.0.1:5000:5000 "$REGISTRY_IMAGE" >/dev/null
for _ in $(seq 1 30); do curl -fsS "http://$REG/v2/" >/dev/null 2>&1 && break; sleep 1; done
publish 1111111

step "准备：宿主机 80 / 443 有没有人占（被占就改用空闲高端口，只在 CI）"
read -r WEB_HTTP WEB_HTTPS < <(scripts/ci-web-ports.sh pick) || fail "挑不到空闲端口"
echo "这次 web 对外端口：$WEB_HTTP、$WEB_HTTPS"

step "① sudo crm install --production（默认开 loginuid 加固）"
sudo deploy/crm install --production
sudo test -f "$HOME_DIR/compose.yml" || fail "没有 $HOME_DIR/compose.yml"
# crm-a-batch#1#12：安装目录只有 root 能进（700）；跑 CI 的普通用户进不去
[ "$(sudo stat -c %a "$HOME_DIR")" = 700 ] || fail "$HOME_DIR 权限不是 700（$(sudo stat -c %a "$HOME_DIR")）"
if test -r "$HOME_DIR/crm"; then fail "普通用户还读得到 $HOME_DIR/crm"; fi
sudo grep -q '^CRM_DEPLOY=production$' "$HOME_DIR/.env" || fail ".env 不是生产模板"
if sudo grep -qE '^  mt5-sim:' "$HOME_DIR/compose.yml"; then fail "生产编排里有 mt5-sim 服务"; fi
systemctl is-active --quiet crm-deploy.timer || fail "crm-deploy.timer 没开"
systemctl is-active --quiet crm-backup.timer || fail "crm-backup.timer 没开"
command -v age >/dev/null || fail "install --production 没装 age"
# crm-a-batch#1 PR-1：80 / 443 按来源地址的连接上限（iptables DOCKER-USER）真装上了，单元在跑
systemctl is-active --quiet crm-connlimit.service || { sudo systemctl status crm-connlimit.service --no-pager || true; fail "crm-connlimit.service 没在跑"; }
cl_st=$(sudo "$HOME_DIR/crm" connlimit status) || fail "连接上限规则不在：$cl_st"
echo "$cl_st"
# #288 审查 🟡1 / 🟢1：status 写明挂在哪块网卡、每条规则挡过几次（真 iptables -v 的输出格式在这里核）
grep -qE '挂在网卡 [^ ]+ 上（自动认的）' <<<"$cl_st" && grep -qE '被挡过：443 端口 [0-9]+ 次、80 端口 [0-9]+ 次' <<<"$cl_st" || fail "connlimit status 没打印网卡和挡过几次：$cl_st"
sudo iptables -L DOCKER-USER -n --line-numbers | grep -F '/* crm-connlimit */'
[ "$(sudo iptables -L DOCKER-USER -n | grep -cF '/* crm-connlimit */')" = 2 ] || fail "DOCKER-USER 里 crm-connlimit 规则不是 2 条（80、443 各一条）"
# 同一份规则文本在真内核上真的按来源地址限住：用 crm 脚本生成的规则（只换网卡、端口、上限）挡一个临时服务。
# 客户端放在宿主机上两个单独的网络命名空间里，经 veth 接到同一个网桥，从"外面"进来（同公网客户：PREROUTING 做 DNAT → FORWARD → DOCKER-USER）。
# 不用容器当客户端（CI 第 2 次）：从 docker0 / 别的 Docker 网络连宿主机映射端口，nat 表 DOCKER 链里有"-i <网桥> -j RETURN"，
# 不做 DNAT、走 docker-proxy（INPUT），根本不经过 DOCKER-USER，有没有规则都连上 20 个。
# 每次连 20 个、都不关：有规则时一个地址只连上 8 个、后面的被 RST；第一个地址占着 8 个的同时，第二个地址照样连上 8 个（按地址分开算，
# #288 审查 🟢3：只用一个地址的话，把 --connlimit-mask 32 改成 0 也测不出来）；删掉规则后又都连得上
step "  连接上限真生效（临时服务 + 同一份规则：一个来源地址最多 8 个，两个地址分开算）"
CL_PORT=18447 CL_BR=crm-cl-br CL_HOST=10.199.0.1
cl_cleanup() { for n in 1 2; do sudo ip netns del "crm-cl-ns$n" 2>/dev/null || true; done; sudo ip link del "$CL_BR" 2>/dev/null || true; docker rm -f crm-cl-srv >/dev/null 2>&1 || true; docker network rm crm-cl-test >/dev/null 2>&1 || true; }
docker network create crm-cl-test >/dev/null
docker run -d --name crm-cl-srv --network crm-cl-test -p "0.0.0.0:$CL_PORT:5000" "$REGISTRY_IMAGE" >/dev/null
for _ in $(seq 1 30); do curl -fsS "http://127.0.0.1:$CL_PORT/v2/" >/dev/null 2>&1 && break; sleep 1; done
sudo ip link add "$CL_BR" type bridge
sudo ip addr add "$CL_HOST/24" dev "$CL_BR"
sudo ip link set "$CL_BR" up
for n in 1 2; do
  sudo ip netns add "crm-cl-ns$n"
  sudo ip link add "crm-cl-h$n" type veth peer name "crm-cl-c$n"
  sudo ip link set "crm-cl-h$n" master "$CL_BR"
  sudo ip link set "crm-cl-h$n" up
  sudo ip link set "crm-cl-c$n" netns "crm-cl-ns$n"
  sudo ip netns exec "crm-cl-ns$n" ip addr add "10.199.0.$((n + 1))/24" dev "crm-cl-c$n"
  sudo ip netns exec "crm-cl-ns$n" ip link set "crm-cl-c$n" up
  sudo ip netns exec "crm-cl-ns$n" ip link set lo up
  sudo ip netns exec "crm-cl-ns$n" ip route add default via "$CL_HOST"
done
# crm-a-batch#1#12：/opt/crm 改成 700（只有 root 进得去），读装好的 crm 也要 sudo（只 source 拿函数、打印规则参数，不改东西）
mapfile -t CL_RULE < <(sudo bash -c 'source "$1"; connlimit_rule "$2" "$3" 8' _ "$HOME_DIR/crm" "$CL_BR" "$CL_PORT" | sed 's/^crm-connlimit$/crm-connlimit-test/')
[ "${#CL_RULE[@]}" -gt 0 ] || fail "读不到装好的 crm 里的连接上限规则（connlimit_rule 没输出）"
cl_count() { # $1 第几个命名空间，$2 数完以后连接再占着几秒：开 20 个连接都不关，数连上了几个（被挡的是 RST，当场失败、不等；整体最多 60 秒）
  sudo ip netns exec "crm-cl-ns$1" timeout 60 bash -c 'n=0; for i in $(seq 1 20); do if exec {fd}<>"/dev/tcp/$1/$2"; then n=$((n + 1)); fi 2>/dev/null; done; echo "$n"; sleep "$3"' _ "$CL_HOST" "$CL_PORT" "$2"
}
before="$(cl_count 1 0)" || { cl_cleanup; fail "命名空间里的客户端没跑起来（没规则那次）"; }
sudo iptables -I DOCKER-USER "${CL_RULE[@]}"
cl_count 1 15 > /tmp/crm-cl-first.txt & cl_bg=$!
sleep 4
second="$(cl_count 2 0)" || second="出错"
wait "$cl_bg" || true
limited="$(cat /tmp/crm-cl-first.txt)"
sudo iptables -D DOCKER-USER "${CL_RULE[@]}"
after="$(cl_count 1 0)" || after="出错"
cl_cleanup
echo "没规则 $before 个；有规则：第一个地址 $limited 个、它占着时第二个地址 $second 个；删掉规则 $after 个（每次 20 个连接）"
[ "$before" = 20 ] || fail "没规则时应连上 20 个，实际 $before"
[ "$limited" = 8 ] || fail "规则（每个来源地址最多 8 个）下第一个地址应连上 8 个，实际 $limited"
[ "$second" = 8 ] || fail "第一个地址占满 8 个时，第二个地址应照样连上 8 个（按地址分开算），实际 $second"
[ "$after" = 20 ] || fail "删掉规则后应又连上 20 个，实际 $after"
echo "✓ 连接上限按来源地址生效、按地址分开算（同一份规则文本，DOCKER-USER + --ctorigdstport + connlimit --connlimit-mask 32）"
# CI 专用（见开头）：镜像改指本机仓库，发信服务器改成不存在的地址
sudo sed -i -E "s#^(CRM_[A-Z_]+_IMAGE)=ghcr\.io/dollar3651314/(crm-[a-z-]+):production\$#\1=$REG/\2:production#" "$HOME_DIR/.env"
echo 'CRM_SMTP_HOST=smtp.mainflow.invalid' | sudo tee -a "$HOME_DIR/.env" >/dev/null
[ "$(sudo grep -c "^CRM_[A-Z_]*_IMAGE=$REG/" "$HOME_DIR/.env")" = 3 ] || fail "三个镜像变量没改成本机仓库"
# 生产只认的镜像仓库前缀写死在脚本里（#170 复审 🟡4，不从 .env 读），CI 改装好的 /opt/crm/crm 里这一行（只改这一行，改完核对）
sudo sed -i -E "s#^PROD_IMAGE_REGISTRY=ghcr\.io/dollar3651314\$#PROD_IMAGE_REGISTRY=$REG#" "$HOME_DIR/crm"
[ "$(sudo grep -c "^PROD_IMAGE_REGISTRY=$REG\$" "$HOME_DIR/crm")" = 1 ] || fail "装好的 crm 里镜像仓库前缀没改成本机仓库"
# CI 专用（见开头"对外端口"）：80 / 443 被占时只改装好的这一份
sudo scripts/ci-web-ports.sh patch "$HOME_DIR" "$WEB_HTTP" "$WEB_HTTPS" || fail "改对外端口失败"

step "  setup 之前：定时器的 crm update 只说缺哪些变量名、不启动"
lock_retry $CRM update | tee /tmp/mainflow-update0.txt
grep -q 'crm setup' /tmp/mainflow-update0.txt || fail "缺外部变量时没提示用 crm setup"
[ -z "$(docker ps -q --filter label=com.docker.compose.project=crm)" ] || fail "setup 之前就起了容器"

step "② sudo crm setup（在伪终端里逐项输入假值；核对屏幕输出里一个值都没有）"
# 第 8 批 B8-2：备份公钥。Amos 在自己电脑上 age-keygen、私钥进密码管理器；这里在 CI 的临时目录（不在 /opt/crm）生成假的一对，私钥给 backup-mainflow.sh 恢复时用
AGEKEY="${RUNNER_TEMP:-/tmp}/mainflow-amos.agekey"
rm -f "$AGEKEY"; age-keygen -o "$AGEKEY" 2>/dev/null
AGEPUB="$(age-keygen -y "$AGEKEY")"
# 异地目的地：Q2 没定，用本机另一个目录假装
sudo mkdir -p /srv/crm-offsite && sudo chmod 700 /srv/crm-offsite
# 假值，格式和 setup 的核对规则一致；顺序同 deploy/crm 的 SETUP_ITEMS，后面两项是 BACKUP_ITEMS
sudo python3 -I - "$HOME_DIR/crm" \
  'https://mt5.mainflow.invalid' '1000' 'fake-mt5-password-1' \
  'https://topup.mainflow.invalid' 'fake-topup-key-00000001' 'fake-topup-secret-000001' \
  're_fake_mainflow_00000001' 'noreply@mainflow.invalid' 'https://hc.mainflow.invalid/ping/fake' \
  'ops@mainflow.invalid' 'US,KP' 'crm.mainflow.invalid' "$AGEPUB" /srv/crm-offsite <<'PY'
import os, pty, select, sys, time
tool, vals = sys.argv[1], sys.argv[2:]
pid, fd = pty.fork()
if pid == 0:
    os.execv(tool, [tool, "setup"])
out, i, end = b"", 0, time.time() + 120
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
    # 提示语以全角冒号结尾、不换行：等 read -s 关掉回显再输
    if i < len(vals) and out.rstrip(b" ").endswith("：".encode()):
        time.sleep(0.5)
        os.write(fd, vals[i].encode() + b"\r")
        i += 1
_, st = os.waitpid(pid, 0)
text = out.decode("utf-8", "replace")
leaked = [n for n, v in enumerate(vals) if v in text]
if i != len(vals): sys.exit("setup 只问了 %d 项（应 %d 项）" % (i, len(vals)))
if leaked: sys.exit("setup 的屏幕输出里出现了输入的值（第 %s 项）" % leaked)
if "启动检查：通过" not in text: sys.exit("setup 最后的启动检查没通过")
if "备份配置：通过" not in text: sys.exit("setup 的备份配置没通过")
sys.exit(os.waitstatus_to_exitcode(st))
PY
[ "$(sudo stat -c '%a' "$HOME_DIR/.env")" = 600 ] || fail ".env 权限不是 600"

step "③ 发布并启动：等定时器每分钟的 crm update 第一次起来（新装库跑全部迁移）"
# 上限 600 秒：e2e job 30 分钟，前面冒烟用到约 16 分钟，这一步正常约 6 分钟；以前 1200 秒比剩余时间长，卡住时 job 被"取消"、
# 诊断那一步不跑（B8-3 协调）。新装库跑全部迁移本机 / CI 约 68 秒（V13 种 100 万登录号），600 秒仍有余量
t3="$(date '+%Y-%m-%d %H:%M:%S')"
wait_for 600 "crm-app 健康" app_healthy
wait_for 120 "记下第一版" releases_at_least 1
# crm-prod-first-start#1：只看最后状态会漏掉"中途失败一次、下一分钟自己好了"（以前 39 次里 13 次：第一次 crm update 时 mysql 还在初始化，
# crm-app 连不上库退出、被 restart 拉起，--wait 当场失败，告警"健康检查没通过"）。这一步开始以来 crm-deploy.service 不能失败过、不能发过健康告警。
# crm-app 重启次数也要是 0：变异（去掉起库的 --wait）3 次 CI 里 crm-app 3 次都因连不上库退出、被拉起过一次，只有 1 次正好被 --wait 看见、
# 发了告警；另外 2 次没告警，只看告警会漏。新容器第一次起，先等库健康后不该退出
restarts="$(docker inspect -f '{{.RestartCount}}' crm-crm-app-1 2>/dev/null || echo 读不到)"
echo "crm-app 重启次数：$restarts"
bad="$(sudo journalctl -u crm-deploy.service --since "$t3" --no-pager -o cat | grep -E "Failed with result|健康检查没通过" || true)"
[ "$restarts" = 0 ] || bad="${bad:+$bad；}crm-app 第一次启动后重启过 $restarts 次"
[ -z "$bad" ] || {
  sudo journalctl -u crm-deploy.service --since "$t3" --no-pager -n 80 || true
  # 同一个容器被 restart 拉起过时，docker logs 里还留着上一次退出前的输出：挑连库失败、启动失败的行
  docker logs crm-crm-app-1 2>&1 | grep -E "Communications link failure|Connection refused|APPLICATION FAILED TO START|FlywayException" | head -n 8 || true
  fail "第一次启动时 crm update 中途失败过、发过健康告警或 crm-app 退出重启过（最后虽然好了，生产上 Amos 会收到误报）：$bad"; }
[ "$(running_rev)" = 1111111 ] || fail "跑的不是第一版（$(running_rev)）"
for s in mysql redis mt-gateway crm-app web; do
  [ -n "$(docker ps -q --filter label=com.docker.compose.project=crm --filter "label=com.docker.compose.service=$s")" ] || fail "$s 没在跑"
done
[ -z "$(docker ps -a -q --filter label=com.docker.compose.service=mt5-sim)" ] || fail "生产机起了 mt5-sim"
docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' crm-crm-app-1 | grep -qx 'SPRING_PROFILES_ACTIVE=prod' || fail "crm-app 的 profile 不是 prod"
curl -fsS http://127.0.0.1:8081/api/ping >/dev/null || true

step "④ sudo crm operators list"
$CRM operators list

step "⑤ 再发一版（2222222），等定时器换上"
publish 2222222
wait_for 600 "换上第二版" rev_is 2222222
wait_for 120 "记下第二版" releases_at_least 2
sudo cat "$HOME_DIR/.releases"

# CI 专用的执行人核对放行（见开头）：其余原样执行装好的 /opt/crm/crm
# 只跳过"认不认这个人"，照样 identify（审计要带登录身份；第 3 次 CI 没调它，审计因 id_path 未设没记进去）
as_operator() { sudo bash -c 'source /opt/crm/crm; check_operator() { identify; say "（CI：执行人核对放行，登录身份 $id_path；真核对见 deploy/crm.test.mjs）"; }; main "$@"' _ "$@"; }
# 告警、审计都报进了 crm-app（报不进去的才留在队列里）
queue_empty() { sudo test ! -s "$HOME_DIR/.ops-queue" || { sudo cat "$HOME_DIR/.ops-queue"; fail "还有告警 / 审计没报进 crm-app"; }; }

step "⑥ sudo crm rollback --operator CI：先看计划，再 --confirm（定时器正在更新时拿不到锁就重试）"
set +e; lock_retry as_operator rollback --operator CI; rc=$?; set -e
[ "$rc" = 2 ] || fail "不带 --confirm 应只打印计划、退出码 2（实际 $rc）"
# 拿不到锁的重试只在 lock_retry 里一层（#199 审查 🟡C：原来外面还套 12 × 10 秒，两层叠加）
lock_retry as_operator rollback --operator CI --confirm || fail "回滚没成功"
[ "$(running_rev)" = 1111111 ] || fail "回滚后跑的不是第一版（$(running_rev)）"
sudo test -f "$HOME_DIR/.paused" || fail "回滚后没有暂停记号"
out=$(lock_retry $CRM update)
grep -q '自动更新已暂停' <<<"$out" || fail "回滚后 crm update 没有跳过：$out"
sleep 75
[ "$(running_rev)" = 1111111 ] || fail "暂停期间定时器把版本换回去了"
app_healthy || fail "回滚后 crm-app 不健康"
queue_empty
echo "✓ 回滚的审计已报进 crm-app"
# crm-a-batch#1 PR-2：② 的 crm setup 改了值，记的审计（只有变量名）在第一次健康的 update 末尾报进去了
setup_audits=$(docker exec crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_PASSWORD" mysql -ucrm crm -N -B -e "SELECT COUNT(*) FROM audit_log WHERE object_type = '"'server'"' AND object_id = '"'setup'"'"')
[ "${setup_audits:-0}" -ge 1 ] || fail "crm setup 的审计没报进 crm-app（audit_log 里 setup 的行数：${setup_audits:-读不到}）"
echo "✓ crm setup 的审计已报进 crm-app（$setup_audits 条）"

step "⑦ sudo crm update --resume --operator CI：恢复自动更新，回到 production 标签（第二版）"
# 重试只在 lock_retry 里一层（#199 审查 🟡C）；--resume 已删掉暂停记号、之后那次更新没成功的，下面 wait_for 等定时器换上第二版
lock_retry as_operator update --resume --operator CI || sudo test ! -f "$HOME_DIR/.paused" || fail "恢复自动更新没成功（还在暂停）"
wait_for 600 "回到第二版" rev_is 2222222
app_healthy || fail "恢复后 crm-app 不健康"
sudo test ! -f "$HOME_DIR/compose.rollback.yml" || fail "恢复后回滚叠加文件还在"
queue_empty
echo "✓ 恢复自动更新的审计已报进 crm-app"

step "⑦b 编排文件跟上镜像（crm-a-batch#3#7；crm-compose-gate#5 先换工具再换编排）：装好时一致 → 发一版编排改过的 → 告警只发一次、--check 报旧 → 旧工具 update-compose 拒 → 换上带新编排校验值的工具 → 先计划再 --confirm → 一致"
out=$(lock_retry $CRM update-compose --check) || fail "装好后编排文件应和镜像里的生产编排一致：$out"
echo "$out"
cmp_dir=$(mktemp -d)
cp deploy/compose.prod.yml "$cmp_dir/compose.prod.yml"
printf '\n# 主流程 ⑦b：编排改过一版（crm-a-batch#3#7；只多一行注释，容器配置不变）\n' >> "$cmp_dir/compose.prod.yml"
t7b="$(date '+%Y-%m-%d %H:%M:%S')"
COMPOSE_PROD_SRC="$cmp_dir/compose.prod.yml" publish 3333333
wait_for 600 "换上第三版" rev_is 3333333
set +e; out=$(lock_retry $CRM update-compose --check); rc=$?; set -e
[ "$rc" = 1 ] && grep -q '编排文件旧' <<<"$out" || fail "换上编排改过的一版后 --check 应报编排文件旧、退出码 1（实际 $rc）：$out"
# 再过两轮定时更新，告警还是只有一条（同一对"本机 / 应为"只发一次）
sleep 130
n=$(sudo journalctl -u crm-deploy.service --since "$t7b" --no-pager -o cat | grep -c '告警：！！！编排文件旧' || true)
[ "$n" = 1 ] || { sudo journalctl -u crm-deploy.service --since "$t7b" --no-pager -o cat | grep -E '编排文件旧' || true; fail "编排文件旧的告警应只发 1 次（实际 $n 次）"; }
grep -q '已告警过，不再重复发' <<<"$(sudo journalctl -u crm-deploy.service --since "$t7b" --no-pager -o cat)" || fail "后面几轮没有\"已告警过\"的提醒"
# crm-compose-gate#5：工具只认自己写死的编排 sha。还没换工具时，编排改过的镜像一律拒，编排文件不动、不留备份
set +e; out=$(lock_retry as_operator update-compose --operator CI 2>&1); rc=$?; set -e
[ "$rc" = 1 ] && grep -q '不是这版工具认的那一份' <<<"$out" || fail "没换工具前 update-compose 应拒绝（退出码 1，实际 $rc）：$out"
sudo cmp -s deploy/compose.prod.yml "$HOME_DIR/compose.yml" || fail "拒绝时编排文件被动了"
[ -z "$(sudo sh -c "ls $HOME_DIR/compose.yml.bak-* 2>/dev/null")" ] || fail "拒绝时留了编排备份"
echo "✓ 没换工具前 update-compose 拒绝，编排文件没动"
# 换工具：真服务器上是 Amos 执行 sudo crm tool-verify <提交号>（向 GitHub 核实提交在 main 上、核项目地图里的工具校验值）后 install 下载的工具；
# 这里的版本号是假的、GitHub 上没有，tool-verify 由 deploy/crm.test.mjs 测。新工具和旧工具只差写死的编排校验值，只改那一行
# （装好的工具前面已经改过镜像仓库前缀等，不能整份换成仓库里的 deploy/crm）
new_sha=$(sha256sum "$cmp_dir/compose.prod.yml" | cut -d' ' -f1)
[ "$(sudo grep -c '^KNOWN_COMPOSE_PROD=[0-9a-f]\{64\}$' "$HOME_DIR/crm")" = 1 ] || fail "装好的 crm 里 KNOWN_COMPOSE_PROD 不是正好一行"
sudo sed -i -E "s/^KNOWN_COMPOSE_PROD=[0-9a-f]{64}\$/KNOWN_COMPOSE_PROD=$new_sha/" "$HOME_DIR/crm"
[ "$(sudo grep -c "^KNOWN_COMPOSE_PROD=$new_sha\$" "$HOME_DIR/crm")" = 1 ] || fail "换工具后 KNOWN_COMPOSE_PROD 没改成新编排的校验值"
set +e; lock_retry as_operator update-compose --operator CI; rc=$?; set -e
[ "$rc" = 2 ] || fail "不带 --confirm 应只打印计划、退出码 2（实际 $rc）"
sudo cmp -s deploy/compose.prod.yml "$HOME_DIR/compose.yml" || fail "只打印计划时编排文件被动了"
lock_retry as_operator update-compose --operator CI --confirm || fail "update-compose 没成功"
sudo cmp -s "$cmp_dir/compose.prod.yml" "$HOME_DIR/compose.yml" || fail "换上的编排文件不是镜像里那一份"
bak=$(sudo sh -c "ls $HOME_DIR/compose.yml.bak-* 2>/dev/null | tail -n 1")
[ -n "$bak" ] && sudo cmp -s deploy/compose.prod.yml "$bak" || fail "旧编排文件没备份（$bak）"
lock_retry $CRM update-compose --check || fail "换完后 --check 应报一致"
app_healthy || fail "换完编排文件后 crm-app 不健康"
queue_empty
echo "✓ 编排文件告警只发一次、update-compose 换上后一致，告警和审计已报进 crm-app"

step "⑧ sudo crm admin-ip（prod-blockers#1）：生产白名单空表拒登 → add 后能过白名单 → 删最后一行要 --allow-empty"
# 在 crm-app 容器里直接发后台登录（来源 127.0.0.1，不经 web）。不经 web 的原因：生产模板开了 CRM_WEB_PUBLIC=1，CI 没证书时 web 的 80 只回答证书验证、
# 别的回 503（#187 第一次走这步时就是这个 503）；宿主机经端口映射进来的在 crm-app 看来是网桥网关，生产一律 503，也测不了白名单。
# 只看白名单这一关：空表 → 403 IP_DENIED；加了 127.0.0.1 → 不再是 403（邮箱不存在，回登录失败）。
# shellcheck disable=SC2016 # 这段在容器里展开
login_status() {
  docker exec crm-crm-app-1 bash -c 'export LC_ALL=C; b="{\"email\":\"nobody@ci.invalid\",\"password\":\"x\"}"
exec 3<>/dev/tcp/127.0.0.1/8080 || exit 9
printf "POST /api/admin/auth/login HTTP/1.0\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: %s\r\n\r\n%s" "${#b}" "$b" >&3
IFS=" " read -r _ code _ <&3; printf "%s" "$code"'
}
wait_for 120 "crm-app 健康" app_healthy
$CRM admin-ip list | tee /dev/stderr | grep -q '白名单是空的' || fail "新装的生产机白名单应是空的"
[ "$(login_status)" = 403 ] || fail "生产空白名单时后台登录应是 403（实际 $(login_status)）"
set +e; as_operator admin-ip add 0.0.0.0/0 --operator CI; rc=$?; set -e
[ "$rc" = 1 ] || fail "0.0.0.0/0 应被拒（退出码 1，实际 $rc）"
as_operator admin-ip add 127.0.0.1 --note 'CI 主流程' --operator CI | tee /dev/stderr | grep -q '合计 1 行' || fail "add 后白名单应有 1 行"
st=$(login_status); [ -n "$st" ] && [ "$st" != 403 ] || fail "加了 127.0.0.1 后登录不应再是 403（实际 ${st:-无响应}）"
set +e; out=$(as_operator admin-ip remove 127.0.0.1 --operator CI); rc=$?; set -e
[ "$rc" = 1 ] && grep -q '最后一行' <<<"$out" || fail "删最后一行没带 --allow-empty 应被拒并提示（退出码 $rc：$out）"
as_operator admin-ip remove 127.0.0.1 --operator CI --allow-empty | grep -q '合计 0 行' || fail "带 --allow-empty 应删掉"
[ "$(login_status)" = 403 ] || fail "删空后后台登录应回到 403"
echo "✓ crm admin-ip 主流程走通"

step "⑨ 上线前压测（crm-prod-loadtest-flow#1）：和 Amos 同一条命令 sudo crm loadtest seed / run（node 官方镜像的临时容器；run 经 web 的 443，crm-a-batch#4）"
# 和真生产机一样的顺序：首次部署之后、建首位超管之前压（Q3）；规模只够走通（正式压测的规模、时长由 Amos 在生产机上按运维手册第 9 节给）
# 脚本目录：Amos 按运维手册第 9 节下载到 /opt/crm/loadtest-scripts（属 root）；这里从这次检出的 scripts/loadtest 拷同一提交的文件到同一位置
# 检出目录属 runner（不属 root）：crm loadtest 应拒（审查 🟡1，node 容器拿着 docker.sock，脚本等于 root 权限）
set +e; out=$(as_operator loadtest seed --operator CI --scripts "$PWD/scripts/loadtest" --scale 0.0005 --months 1 2>&1); rc=$?; set -e
echo "$out" | tail -2
[ "$rc" = 2 ] && grep -q '要属 root' <<<"$out" || fail "不属 root 的脚本目录 crm loadtest 应拒（退出码 $rc）"
# 和运维手册第 9 节一样放进属 root 的目录（手册是 sudo curl 下载，这里从检出目录拷同一提交的文件），权限 755 / 644
LT_DIR=/opt/crm/loadtest-scripts
sudo install -d -o root -g root -m 755 "$LT_DIR"
for f in seed.mjs run.mjs guard.mjs report.mjs lists.k6.js endpoints.json; do sudo install -o root -g root -m 644 "scripts/loadtest/$f" "$LT_DIR/$f"; done
as_operator loadtest seed --operator CI --scripts "$LT_DIR" --scale 0.0005 --months 1 || fail "crm loadtest seed 没成功"
# crm-a-batch#4：压测经 web 的 443（和真实客户同一条路）。还没有证书时拒绝，不退回直连 crm-app；拒了也要收尾（白名单删掉、压测管理员停用）
set +e; out=$(as_operator loadtest run --operator CI --scripts "$LT_DIR" --smoke --vus 4 --duration 20s 2>&1); rc=$?; set -e
echo "$out" | tail -3
[ "$rc" != 0 ] && grep -q 'web 还没有证书' <<<"$out" || fail "没有证书时 crm loadtest run 应拒并说先申请证书（退出码 $rc）"
$CRM admin-ip list | grep -q '白名单是空的' || fail "没证书被拒后白名单里压测那一行应已删掉"
# CI 没有 Let's Encrypt：照正式证书的形状造一条三级链（根 → 中间 → 叶，crm-a-batch#4#2，#292 复审 🔴1：以前用一张自签证书，叶自己就是根，
# 测不出"fullchain 不含根时校验失败"）。fullchain.pem = 叶 + 中间、不含根（和 Let's Encrypt 的一样），放在 certbot 的位置，照运维手册第 8 节执行 crm reload-web
LT_DOMAIN=$(sudo sed -n 's/^CRM_DOMAIN=//p' "$HOME_DIR/.env" | tail -1)
[ -n "$LT_DOMAIN" ] || fail ".env 里没有 CRM_DOMAIN"
LT_PKI=$(mktemp -d)
printf 'basicConstraints=critical,CA:true\nkeyUsage=critical,keyCertSign,cRLSign\n' > "$LT_PKI/ca.ext"
printf 'basicConstraints=critical,CA:false\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:%s\n' "$LT_DOMAIN" > "$LT_PKI/leaf.ext"
{
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=CI LT Root" -addext basicConstraints=critical,CA:true -addext keyUsage=critical,keyCertSign,cRLSign -keyout "$LT_PKI/root.key" -out "$LT_PKI/root.pem" &&
    openssl req -newkey rsa:2048 -nodes -subj "/CN=CI LT Intermediate" -keyout "$LT_PKI/int.key" -out "$LT_PKI/int.csr" &&
    openssl x509 -req -in "$LT_PKI/int.csr" -CA "$LT_PKI/root.pem" -CAkey "$LT_PKI/root.key" -CAcreateserial -days 2 -extfile "$LT_PKI/ca.ext" -out "$LT_PKI/int.pem" &&
    openssl req -newkey rsa:2048 -nodes -subj "/CN=$LT_DOMAIN" -keyout "$LT_PKI/leaf.key" -out "$LT_PKI/leaf.csr" &&
    openssl x509 -req -in "$LT_PKI/leaf.csr" -CA "$LT_PKI/int.pem" -CAkey "$LT_PKI/int.key" -CAcreateserial -days 1 -extfile "$LT_PKI/leaf.ext" -out "$LT_PKI/leaf.pem"
} 2>/dev/null || fail "生成三级证书链失败"
sudo install -d -m 700 /etc/letsencrypt/live/crm
cat "$LT_PKI/leaf.pem" "$LT_PKI/int.pem" | sudo tee /etc/letsencrypt/live/crm/fullchain.pem >/dev/null
sudo install -m 600 "$LT_PKI/leaf.key" /etc/letsencrypt/live/crm/privkey.pem
rm -rf "$LT_PKI"
[ "$(sudo grep -c 'BEGIN CERTIFICATE' /etc/letsencrypt/live/crm/fullchain.pem)" = 2 ] || fail "fullchain 应是叶 + 中间两张、不含根"
$CRM reload-web || fail "crm reload-web 没成功"
as_operator loadtest run --operator CI --scripts "$LT_DIR" --smoke --vus 4 --duration 20s || fail "crm loadtest run 没成功"
sudo test -s "$HOME_DIR/loadtest/loadtest-report.md" || fail "没有压测报告"
grep -q '经 web 的 443，HTTPS、正式域名' <(sudo cat "$HOME_DIR/loadtest/loadtest-report.md") || fail "报告里没写明经 web 的 443（和真实客户同一条路）"
# 真经过了 web：web 的访问日志里有压测管理员登录和列表请求（来源是 crm 网络里压测容器的地址，不是网关）
docker logs crm-web-1 2>&1 | grep -E 'POST /api/admin/auth/login' | tail -2
[ "$(docker logs crm-web-1 2>&1 | grep -cE '"GET /api/admin/[^ ]+ HTTP/[0-9.]+" 200')" -ge 4 ] || fail "web 的访问日志里没有压测的后台请求（压测没经过 web？）"
gw=$(docker network inspect -f '{{range .IPAM.Config}}{{.Gateway}}{{end}}' crm-net)
if docker logs crm-web-1 2>&1 | grep -E '/api/admin/' | grep -q "^$gw "; then fail "web 看到的压测来源是网关 $gw（走了宿主机端口？按地址限流会把压测变成压限流）"; fi
echo "✓ 压测经 web 的 443 走通（来源是压测容器各自的地址，不是网关 $gw）"
$CRM admin-ip list | tee /dev/stderr | grep -q '白名单是空的' || fail "压完白名单里压测那一行应已删掉"
# shellcheck disable=SC2016 # 这段在容器里展开
lt_status=$(docker exec crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_PASSWORD" mysql -ucrm crm -N -B -e "SELECT status FROM staff WHERE email_lc = '"'lt-admin@loadtest.invalid'"'"')
[ "$lt_status" = DISABLED ] || fail "压完压测管理员应是停用的（实际 ${lt_status:-没有这一行}）"
echo "✓ 压测走通：白名单空、压测管理员已停用"
step "  压到一半按 Ctrl-C（审查 🟡3）：在伪终端里跑同一条 crm loadtest run，k6 起来后往终端写 Ctrl-C——压测容器都停、白名单删掉、压测管理员停用"
# 伪终端：和 Amos 在 SSH 里按 Ctrl-C 一样由终端给前台进程组发 SIGINT（sudo 用 use_pty 时它把 ^C 转进自己的伪终端，效果相同）
python3 - "$LT_DIR" <<'PY' || fail "压到一半按 Ctrl-C 没按预期停下、收尾"
import os, pty, select, subprocess, sys, time
lt_dir = sys.argv[1]
cmd = ['sudo', 'bash', '-c', 'source /opt/crm/crm; check_operator() { identify; }; main "$@"', '_',
       'loadtest', 'run', '--operator', 'CI', '--scripts', lt_dir, '--smoke', '--vus', '2', '--duration', '300s']
pid, fd = pty.fork()
if pid == 0:
    os.execvp(cmd[0], cmd)
out = b''
def pump(t):
    global out
    end = time.time() + t
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.5)
        if r:
            try:
                b = os.read(fd, 4096)
            except OSError:
                return False
            if not b:
                return False
            out += b
        if os.waitpid(pid, os.WNOHANG)[0]:
            return False
    return True
def k6_running():
    return subprocess.run(['docker', 'ps', '-q', '-f', 'label=app.crm.loadtest=k6'], capture_output=True, text=True).stdout.strip() != ''
deadline = time.time() + 180
while time.time() < deadline and not k6_running():
    if not pump(1):
        sys.stdout.write(out.decode(errors='replace')); print('✗ k6 还没起来 crm loadtest run 就退出了'); sys.exit(1)
if not k6_running():
    sys.stdout.write(out.decode(errors='replace')); print('✗ 180 秒内 k6 没起来'); sys.exit(1)
time.sleep(3)
t0 = time.time()
os.write(fd, b'\x03')
alive = pump(60)
took = time.time() - t0
sys.stdout.write(out.decode(errors='replace'))
if alive:
    os.kill(pid, 9); print('✗ 按 Ctrl-C 60 秒后 crm loadtest run 还没退出'); sys.exit(1)
try:
    os.waitpid(pid, 0)
except ChildProcessError:
    pass
print(f'按 Ctrl-C 后 {took:.1f} 秒退出')
left = subprocess.run(['sh', '-c', "docker ps -a -q -f name='^crm-loadtest-'; docker ps -a -q -f label=app.crm.loadtest=k6"], capture_output=True, text=True).stdout.strip()
if left:
    print('✗ 还有压测容器没停：' + left.replace('\n', ' ')); sys.exit(1)
PY
$CRM admin-ip list | grep -q '白名单是空的' || fail "Ctrl-C 之后白名单里压测那一行应已删掉"
# shellcheck disable=SC2016 # 这段在容器里展开
lt_status=$(docker exec crm-mysql-1 sh -c 'MYSQL_PWD="$CRM_DB_PASSWORD" mysql -ucrm crm -N -B -e "SELECT status FROM staff WHERE email_lc = '"'lt-admin@loadtest.invalid'"'"')
[ "$lt_status" = DISABLED ] || fail "Ctrl-C 之后压测管理员应是停用的（实际 ${lt_status:-没有这一行}）"
echo "✓ 压到一半 Ctrl-C：压测容器都停了、白名单空、压测管理员已停用"
step "  压完建首位超管：crm admin-init 不被压测管理员挡住（邀请链接不打进日志）"
out=$(as_operator admin-init --email amos@mainflow.invalid --name Amos --operator CI --confirm) || { grep -v 'invite' <<<"$out"; fail "压测之后 admin-init 没建成"; }
grep -q '已建首位超管' <<<"$out" || fail "admin-init 没说已建首位超管"
step "  建了首位超管以后：压测按已上线拒（库里有压测以外的员工）"
set +e; out=$(as_operator loadtest seed --operator CI --scripts "$LT_DIR" --scale 0.0005 --months 1 2>&1); rc=$?; set -e
echo "$out" | tail -3
[ "$rc" = 2 ] && grep -q '按已上线对待' <<<"$out" || fail "建了首位超管以后 crm loadtest seed 应按已上线拒（退出码 $rc）"
echo "✓ 首位超管建成后，压测一律拒"

step "加固检查（只读）"
hc=$($CRM harden-check || true); echo "$hc"
grep -qF "✓ 安装目录 $HOME_DIR 权限 700" <<<"$hc" || fail "harden-check 没核安装目录 700"

echo
echo "主流程通过：install --production（含连接上限）→ setup → 自动发布启动 → operators list → 再发一版 → rollback → update --resume → admin-ip → 上线前压测 → 首位超管"
