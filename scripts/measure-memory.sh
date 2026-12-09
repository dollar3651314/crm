#!/usr/bin/env bash
# crm 整套容器的内存实测（DP-2 第 ⑦ 条、C75；PR #6 运维安全 🔴1、🟡1）。只读 cgroup 和 docker inspect，不改任何东西，不需要任何凭据。
# 用法：sudo scripts/measure-memory.sh [--nmt]
#   每个 crm 容器打一行：上限、mem+swap 上限、当前、峰值、常驻（anon/rss）和页缓存（file/cache）分开、
#   碰上限次数（v1 failcnt / v2 memory.events 的 max）、被内核 OOM 杀的次数（v1 oom_control / v2 oom_kill）、OOMKilled、重启次数。
#   --nmt：容器里的 Java 进程要带 -XX:NativeMemoryTracking=summary（compose 的 CRM_JVM_* 里加），用宿主机的 jcmd（JCMD 变量，默认 PATH 里的）
#          读 VM.native_memory summary，打印 Total committed（用它核对"约 30 MB 本机开销"的估计）和堆、元空间、类、线程、代码缓存、GC 等各区提交量。
#          注意（PR #6 运维安全 🟡B）：
#          ① 在 .env 里写 CRM_JVM_* 会**整串替换** compose.yml 里的默认值，漏抄一项上限实测就失真。要整串照抄默认值、只在末尾加 NMT，例如：
#             CRM_JVM_APP=-Xms64m -Xmx128m -XX:MaxMetaspaceSize=80m -XX:ReservedCodeCacheSize=32m -XX:MaxDirectMemorySize=8m -Xss512k -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -XX:TrimNativeHeapInterval=5000 -XX:NativeMemoryTracking=summary
#             CRM_JVM_GATEWAY=-Xms32m -Xmx64m -XX:MaxMetaspaceSize=52m -XX:ReservedCodeCacheSize=28m -XX:MaxDirectMemorySize=8m -Xss256k -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -XX:TrimNativeHeapInterval=5000 -XX:NativeMemoryTracking=summary
#             CRM_JVM_SIM=-Xms32m -Xmx56m -XX:MaxMetaspaceSize=56m -XX:ReservedCodeCacheSize=16m -XX:TieredStopAtLevel=1 -XX:MaxDirectMemorySize=4m -Xss256k -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError -XX:TrimNativeHeapInterval=5000 -XX:NativeMemoryTracking=summary
#             （以 deploy/compose.yml 里当时的默认值为准；NMT 自己约占 3～4 MB）。测完把这三行从 .env 删掉，让 crm update 换回默认值。
#          ② 镜像是 JRE，容器里没有 jcmd：宿主机要有一个**同为 JDK 25** 的 jcmd（版本不同 attach 会失败），用 JCMD=/路径/bin/jcmd 指定，用 root 跑。
#   另外数各容器日志里"CodeCache is full"出现几次（代码缓存满了不会 OOM，只会停 JIT、悄悄变慢）。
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
for c in $(docker ps -a --filter label=com.docker.compose.project=crm --format '{{.Names}}' | sort); do
  n=$(docker logs "$c" 2>&1 | grep -c 'CodeCache is full')
  [ "$n" -gt 0 ] && echo "警告：$c 的日志里有 $n 次\"CodeCache is full\"（代码缓存满了，JIT 已停，要调大 ReservedCodeCacheSize）"
done
if [ $NMT = 1 ]; then
  for c in $(docker ps --filter label=com.docker.compose.project=crm --format '{{.Names}}' | sort); do
    pid=$(docker inspect -f '{{.State.Pid}}' "$c")
    [ -r "/proc/$pid/cmdline" ] && tr '\0' ' ' < "/proc/$pid/cmdline" | grep -q java || continue
    echo "== $c（宿主机 pid $pid）NMT"
    "$JCMD" "$pid" VM.native_memory summary 2>&1 | grep -E '^(Total|-\s+(Java Heap|Class|Thread|Code|GC|Compiler|Internal|Other|Symbol|Native Memory Tracking|Arena Chunk|Metaspace|Shared class space|Module|Synchronizer|Safepoint|Serviceability|Metadata|String Deduplication|Object Monitors))' | sed 's/^/  /'
  done
fi
