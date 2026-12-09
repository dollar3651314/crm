#!/usr/bin/env bash
# crm 整套容器的内存实测（DP-2 第 ⑦ 条、C75；PR #6 运维安全 🔴1、🟡1）。只读 cgroup 和 docker inspect，不改任何东西，不需要任何凭据。
# 用法：sudo scripts/measure-memory.sh [--nmt]
#   每个 crm 容器打一行：上限、mem+swap 上限、当前、峰值、常驻（anon/rss）和页缓存（file/cache）分开、
#   碰上限次数（v1 failcnt / v2 memory.events 的 max）、被内核 OOM 杀的次数（v1 oom_control / v2 oom_kill）、OOMKilled、重启次数。
#   --nmt：容器里的 Java 进程要带 -XX:NativeMemoryTracking=summary（compose 的 CRM_JVM_* 里加），用宿主机的 jcmd（JCMD 变量，默认 PATH 里的）
#          读 VM.native_memory summary，打印堆、元空间、类、线程、代码缓存、GC、其他各区实际提交量。
#   cgroup v1、v2 都认；开头打印内核、cgroup 版本、有没有交换分区、docker 是否支持限制交换（不支持时 memswap 不生效）。
# 口径：峰值是 cgroup 记的最高用量，含页缓存；"碰上限次数 > 0"说明内核在上限处回收过（页缓存被挤掉是正常的，常驻也顶到上限才危险）。
set -uo pipefail
NMT=0
[ "${1:-}" = --nmt ] && NMT=1
JCMD=${JCMD:-jcmd}
mb() { [ -n "${1:-}" ] && [ "$1" != max ] && echo $(( $1 / 1048576 )) || echo "${1:--}"; }
v2=0
[ -f /sys/fs/cgroup/cgroup.controllers ] && v2=1
echo "内核 $(uname -r)；cgroup v$([ $v2 = 1 ] && echo 2 || echo 1)；交换分区：$(awk 'NR>1{n++} END{print n+0}' /proc/swaps) 个"
docker info 2>&1 | grep -i 'swap limit' || echo "docker 没有报'不支持限制交换'"
printf '%-20s %6s %6s %6s %6s %6s %6s %8s %6s %s\n' 容器 上限 含交换 当前 峰值 常驻 缓存 碰上限 OOM杀 状态
tot_limit=0; tot_peak=0; tot_rss=0
for c in $(docker ps -a --filter label=com.docker.compose.project=crm --format '{{.Names}}' | sort); do
  id=$(docker inspect -f '{{.Id}}' "$c")
  if [ $v2 = 1 ]; then
    d=$(find /sys/fs/cgroup -maxdepth 4 -type d -name "*$id*" | head -1)
    limit=$(cat "$d/memory.max" 2>/dev/null); sw=$(cat "$d/memory.swap.max" 2>/dev/null)
    cur=$(cat "$d/memory.current" 2>/dev/null); peak=$(cat "$d/memory.peak" 2>/dev/null || echo "")
    rss=$(awk '$1=="anon"{print $2}' "$d/memory.stat" 2>/dev/null); cache=$(awk '$1=="file"{print $2}' "$d/memory.stat" 2>/dev/null)
    hit=$(awk '$1=="max"{print $2}' "$d/memory.events" 2>/dev/null); oom=$(awk '$1=="oom_kill"{print $2}' "$d/memory.events" 2>/dev/null)
    swl="swap $(mb "$sw")"
  else
    d=/sys/fs/cgroup/memory/docker/$id
    [ -d "$d" ] || d=$(find /sys/fs/cgroup/memory -maxdepth 3 -type d -name "*$id*" | head -1)
    limit=$(cat "$d/memory.limit_in_bytes" 2>/dev/null); swl=$(mb "$(cat "$d/memory.memsw.limit_in_bytes" 2>/dev/null)")
    cur=$(cat "$d/memory.usage_in_bytes" 2>/dev/null); peak=$(cat "$d/memory.max_usage_in_bytes" 2>/dev/null)
    rss=$(awk '$1=="total_rss"{print $2}' "$d/memory.stat" 2>/dev/null); cache=$(awk '$1=="total_cache"{print $2}' "$d/memory.stat" 2>/dev/null)
    hit=$(cat "$d/memory.failcnt" 2>/dev/null); oom=$(awk '$1=="oom_kill"{print $2}' "$d/memory.oom_control" 2>/dev/null)
  fi
  st=$(docker inspect -f 'OOMKilled={{.State.OOMKilled}} 重启={{.RestartCount}} {{.State.Status}}' "$c")
  printf '%-20s %6s %6s %6s %6s %6s %6s %8s %6s %s\n' "$c" "$(mb "$limit")" "$swl" "$(mb "$cur")" "$(mb "$peak")" "$(mb "$rss")" "$(mb "$cache")" "${hit:--}" "${oom:--}" "$st"
  tot_limit=$((tot_limit + $(mb "$limit"))); [ -n "$peak" ] && tot_peak=$((tot_peak + $(mb "$peak"))); [ -n "$rss" ] && tot_rss=$((tot_rss + $(mb "$rss")))
done
echo "合计：上限 $tot_limit MB；各自峰值之和 $tot_peak MB（含页缓存）；常驻之和 $tot_rss MB"
if [ $NMT = 1 ]; then
  for c in $(docker ps --filter label=com.docker.compose.project=crm --format '{{.Names}}' | sort); do
    pid=$(docker inspect -f '{{.State.Pid}}' "$c")
    [ -r "/proc/$pid/cmdline" ] && tr '\0' ' ' < "/proc/$pid/cmdline" | grep -q java || continue
    echo "== $c（宿主机 pid $pid）NMT"
    "$JCMD" "$pid" VM.native_memory summary 2>&1 | grep -E '^(Total|-\s+(Java Heap|Class|Thread|Code|GC|Compiler|Internal|Other|Symbol|Native Memory Tracking|Arena Chunk|Metaspace|Shared class space|Module|Synchronizer|Safepoint|Serviceability|Metadata|String Deduplication|Object Monitors))' | sed 's/^/  /'
  done
fi
