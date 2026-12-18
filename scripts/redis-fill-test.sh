#!/usr/bin/env bash
# Redis 写满压测（第 1 批 C，PR #8 运维安全 🟡7 留下的"数据上限写满、容器 10 MB 上限"实测；结果见 deploy/compose.yml 里 redis 的说明）：
# 往 crm 整套的 redis 容器里按登录限次计数的样子（INCR + 60 秒过期、键名和 rl:login:… 一样长）一直写，直到 maxmemory 拒写；
# 记下：拒写时的键数、used_memory、容器内存峰值、有没有被 OOM 杀、重启次数。写完删掉自己写的键（前缀 filltest:），不碰别的键。
# 每次运行会先记下容器峰值；要从干净状态测，先 docker restart 这个 redis 容器（峰值随之清零）。
# 只给本机 / 测试环境用：容器所在的 compose 项目不是 crm 就拒绝；不连任何外部服务器。
# 用法：scripts/redis-fill-test.sh [容器名，默认按 compose 标签找 crm 项目的 redis]
set -euo pipefail
c="${1:-$(docker ps -q -f label=com.docker.compose.project=crm -f label=com.docker.compose.service=redis | head -1)}"
[ -n "$c" ] || { echo "找不到 crm 项目的 redis 容器"; exit 2; }
proj=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' "$c")
[ "$proj" = crm ] || { echo "容器 $c 不属于 compose 项目 crm（是 $proj），不压"; exit 2; }
# 写入端另起一个一次性容器（同一个 redis 镜像，连 crm-net 上的 redis），不在 redis 容器里跑 redis-cli：
# 否则 redis-cli 进程的内存也算进 redis 容器的上限，测出来的峰值偏高（第一次压测就是这样）
img=$(docker inspect -f '{{.Config.Image}}' "$c")
net=$(docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' "$c" | awk '{print $1}')
host=$(docker inspect -f '{{.Name}}' "$c" | sed 's#^/##')
r() { docker run --rm -i --network "$net" "$img" redis-cli -h "$host" "$@"; }
info() { r INFO "$1" | tr -d '\r' | awk -F: -v k="$2" '$1==k{print $2}'; }
peak() { # 容器内存峰值（cgroup v2 的 memory.peak，v1 的 max_usage_in_bytes），字节
  docker exec "$c" sh -c 'cat /sys/fs/cgroup/memory.peak 2>/dev/null || cat /sys/fs/cgroup/memory/memory.max_usage_in_bytes 2>/dev/null || echo 0'
}
limit=$(docker inspect -f '{{.HostConfig.Memory}}' "$c")
echo "容器 $c：mem_limit $((limit / 1024 / 1024)) MB；maxmemory $(r CONFIG GET maxmemory | tail -1) 字节，策略 $(r CONFIG GET maxmemory-policy | tail -1)"
echo "开始前：键 $(r DBSIZE)，used_memory $(info memory used_memory)，容器峰值 $(( $(peak) / 1024 )) KB"
batch=2000 n=0 refused=0
pad=$(printf '%0*d' 30 0) # 键名和 rl:login:w:<IPv6 /48> 差不多长
while [ "$refused" -eq 0 ]; do
  out=$(for i in $(seq "$n" $((n + batch - 1))); do printf 'INCR filltest:%s:%s\nEXPIRE filltest:%s:%s 120\n' "$pad" "$i" "$pad" "$i"; done | r 2>&1 | grep -c OOM || true)
  n=$((n + batch))
  [ "$out" -gt 0 ] && refused=1
  [ "$n" -ge 400000 ] && { echo "写了 40 万个键还没拒写，停（maxmemory 没生效？）"; break; }
done
echo "拒写时：大约写了 $n 个键（最后一批里有 $out 条被拒），DBSIZE $(r DBSIZE)，used_memory $(info memory used_memory)（$(info memory used_memory_human)），used_memory_rss $(info memory used_memory_rss_human)"
echo "拒写后再写一条：$(r SET filltest:probe 1 2>&1 | head -1)"
echo "容器峰值 $(( $(peak) / 1024 )) KB / 上限 $((limit / 1024)) KB；OOMKilled=$(docker inspect -f '{{.State.OOMKilled}}' "$c") 重启=$(docker inspect -f '{{.RestartCount}}' "$c") 状态=$(docker inspect -f '{{.State.Status}}' "$c")"
# 清掉自己写的键（SCAN + UNLINK，不用 FLUSHALL）
cur=0
while :; do
  res=$(r SCAN "$cur" MATCH 'filltest:*' COUNT 5000)
  cur=${res%%$'\n'*} # 不用 head：pipefail 下 echo 会因 SIGPIPE 让脚本退出
  keys=$(printf '%s\n' "$res" | sed '1d;/^$/d')
  [ -z "$keys" ] || printf '%s\n' "$keys" | sed 's/^/UNLINK /' | r >/dev/null
  [ "$cur" = 0 ] && break
done
echo "清理后：键 $(r DBSIZE)，used_memory $(info memory used_memory_human)"
