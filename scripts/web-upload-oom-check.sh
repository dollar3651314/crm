#!/usr/bin/env bash
# web（Nginx）在证件上传连发、并发时会不会被 OOM 杀（PR #28 复审；CI run 49093327289 里 web 在"单张 10 MB + 1 字节连发 4 次"时被杀）。
# 只在开发机手动跑（要 root 读宿主机的 cgroup；CI 不跑）。整套要先起来（任意 compose 项目名），它不碰整套里的 web：
# 另起一个临时 web 容器（和整套同一个网络，crm-app 的地址解析得到），内存上限和 compose.yml 一样（默认 16m，mem = memswap、没有重启策略，
# 被杀了就停在那儿看得见），然后对它的 /api/portal/kyc 发：
#   ① 连发 4 次约 30 MB（10 MB + 1 字节、10 MB、10 MB 三个文件，和 e2e 那条一样，crm-app 回 413 DOC_TOO_LARGE）；
#   ② 2 个并发 × 3 轮；③ 4 个并发 1 轮（同一个 IP 超过 2 个时修好的配置回 503 BUSY）。
# 不登录：Nginx 先缓冲请求体的那一步在登录检查之前，没登录的人一样能打（复审第 2 条）。
# 每 0.2 秒读一次临时容器的 cgroup 用量（含页缓存）记最高值，结束时再读 cgroup 自己记的峰值；打印每次的 HTTP 状态、是否被 OOM 杀。
# 把条件调到最严（只在验证时这样，不改 compose.yml）：
#   --tmpfs：把 Nginx 的请求体临时目录 /var/cache/nginx/client_temp 挂成 tmpfs（写进去的字节直接算容器内存）——cgroup v1 的开发机上
#            不这样复现不出来（v1 不像 v2 那样把脏页回写卡在容器上限上）；
#   --mem 12m：把上限再调低。
# 用法：sudo scripts/web-upload-oom-check.sh <web 镜像> <网络> [--tmpfs] [--mem 16m]
#   例：修复前 docker build 一份 staging 上的 web（oomt-web:before），修复后用本分支的（oomt-web:local），网络是整套的网络名
# 退出码：0 = 没被杀、容器还在跑；1 = 被 OOM 杀或容器退出；2 = 用法错、环境不对。结束时删掉临时容器和临时文件。
set -euo pipefail
image=${1:-}; net=${2:-}
[ -n "$image" ] && [ -n "$net" ] || { echo "用法：$0 <web 镜像> <网络> [--tmpfs] [--mem 16m]" >&2; exit 2; }
shift 2
tmpfs=0; mem=16m
while [ $# -gt 0 ]; do
  case "$1" in
    --tmpfs) tmpfs=1; shift ;;
    --mem) mem=${2:?--mem 后面要给大小}; shift 2 ;;
    *) echo "不认识的参数：$1" >&2; exit 2 ;;
  esac
done
[ "$(id -u)" = 0 ] || { echo "要用 root 跑（读宿主机的 cgroup）" >&2; exit 2; }
docker network inspect "$net" >/dev/null 2>&1 || { echo "没有网络 $net（先把整套起来）" >&2; exit 2; }
name=crm-oomcheck-$$
port=${CRM_OOMCHECK_PORT:-18089}
dir=$(mktemp -d)
sampler=
cleanup() { [ -n "$sampler" ] && kill "$sampler" 2>/dev/null; docker rm -f "$name" >/dev/null 2>&1 || true; rm -rf "$dir"; }
trap cleanup EXIT

args=(-d --name "$name" --network "$net" --memory "$mem" --memory-swap "$mem" -p "127.0.0.1:$port:80")
# 目录的属主、权限和镜像里一样（nginx 用户写），只是放进内存
[ "$tmpfs" = 1 ] && args+=(--tmpfs "/var/cache/nginx/client_temp:rw,size=64m,mode=1777")
docker run "${args[@]}" "$image" >/dev/null
for _ in $(seq 1 30); do docker exec "$name" sh -c 'test -s /var/run/nginx.pid' 2>/dev/null && break; sleep 1; done
id=$(docker inspect -f '{{.Id}}' "$name")

# 这个容器的 cgroup 目录（v2 / v1 都认，同 scripts/measure-memory.sh）
if [ -f /sys/fs/cgroup/cgroup.controllers ]; then
  v=2; cg=$(find /sys/fs/cgroup -maxdepth 4 -type d -name "*$id*" | head -1); cur_f=memory.current; peak_f=memory.peak
else
  v=1; cg=/sys/fs/cgroup/memory/docker/$id; [ -d "$cg" ] || cg=$(find /sys/fs/cgroup/memory -maxdepth 3 -type d -name "*$id*" | head -1)
  cur_f=memory.usage_in_bytes; peak_f=memory.max_usage_in_bytes
fi
[ -n "$cg" ] && [ -d "$cg" ] || { echo "找不到容器的 cgroup 目录" >&2; exit 2; }
echo "内核 $(uname -r)，cgroup v$v；镜像 $image；上限 $mem（含交换同值）；请求体临时目录挂 tmpfs：$([ $tmpfs = 1 ] && echo 是 || echo 否)"
echo "启动后用量 $(( $(cat "$cg/$cur_f") / 1024 ))KB"
# 采样：容器被杀后 cgroup 目录会消失，所以最高值写进文件
( max=0; while u=$(cat "$cg/$cur_f" 2>/dev/null); do [ "$u" -gt "$max" ] && { max=$u; echo "$max" > "$dir/max"; }; sleep 0.2; done ) &
sampler=$!

# 三个文件：开头是 JPEG 的魔数，后面随机
mk() { { printf '\xff\xd8\xff\xe0'; head -c $(( $1 - 4 )) /dev/urandom; } > "$dir/$2"; }
mk $((10 * 1048576 + 1)) a.jpg; mk $((10 * 1048576)) b.jpg; mk $((10 * 1048576)) c.jpg
post() {
  curl -sS --noproxy '*' --max-time 30 -o "$dir/body-$1" -w '%{http_code}' "http://127.0.0.1:$port/api/portal/kyc" \
    -F docType=ID_CARD -F docNo=OOMCHECK1 -F expiry=2035-12-31 -F birthDate=1990-01-01 -F country=TH -F nationality=TH \
    -F "front=@$dir/a.jpg;type=image/jpeg" -F "back=@$dir/b.jpg;type=image/jpeg" -F "passport=@$dir/c.jpg;type=image/jpeg" 2>/dev/null || printf '（连不上）'
}
alive() { [ "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null)" = true ]; }
code() { printf '%s' "$1"; [ -s "$dir/body-$2" ] && printf '(%s)' "$(grep -o '"code":"[A-Z_]*"' "$dir/body-$2" | head -1 | cut -d'"' -f4)"; }

dead=0
round() { # 名字 并发数
  local label=$1 n=$2 i out=()
  for i in $(seq 1 "$n"); do post "$label-$i" > "$dir/code-$label-$i" & done
  # shellcheck disable=SC2046 # 进程号逐个作为参数
  wait $(jobs -p | grep -v "^$sampler$") 2>/dev/null || true
  for i in $(seq 1 "$n"); do out+=("$(code "$(cat "$dir/code-$label-$i")" "$label-$i")"); done
  echo "  $label：${out[*]}"
  alive || { dead=1; return 1; }
}
echo "① 连发 4 次（每次约 30 MB）"
for k in 1 2 3 4; do round "连发$k" 1 || break; done
if [ $dead = 0 ]; then echo "② 2 个并发 × 3 轮"; for k in 1 2 3; do round "并发2-$k" 2 || break; done; fi
if [ $dead = 0 ]; then echo "③ 4 个并发 1 轮"; round "并发4" 4 || true; fi
sleep 0.5
kill "$sampler" 2>/dev/null || true; sampler=
peak=$(cat "$cg/$peak_f" 2>/dev/null || true)
# 碰上限次数：内核在上限处回收过几次（页缓存被挤掉）；v1 是 failcnt（及含交换的 memsw.failcnt），v2 是 memory.events 的 max。
# 2026-12-13 开发机（内核 6.18、cgroup v1）实测：峰值已经顶到 16384 KB 时这两个计数仍是 0，v1 上以"峰值是否到上限"为准
if [ $v = 2 ]; then hit=$(awk '$1=="max"{print $2}' "$cg/memory.events" 2>/dev/null || true); else hit="$(cat "$cg/memory.failcnt" 2>/dev/null || echo ?) / 含交换 $(cat "$cg/memory.memsw.failcnt" 2>/dev/null || echo ?)"; fi
sampled=$(cat "$dir/max" 2>/dev/null || echo 0)
st=$(docker inspect -f 'OOMKilled={{.State.OOMKilled}} 状态={{.State.Status}} 退出码={{.State.ExitCode}}' "$name")
echo "结果：$st；采样最高 $(( sampled / 1024 ))KB；cgroup 记的峰值 $([ -n "$peak" ] && echo "$(( peak / 1024 ))KB" || echo '读不到（容器已退出）')；碰上限 ${hit:-读不到} 次"
if [ $dead = 1 ] || ! alive; then docker logs --tail 5 "$name" 2>&1 | sed 's/^/  日志：/'; echo "✗ web 被杀或退出了"; exit 1; fi
echo "✓ web 没被杀"
