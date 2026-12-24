#!/usr/bin/env bash
# 生产机主流程（scripts/deploy-mainflow.sh）的 CI 专用：GitHub runner 上 80 / 443 被别的进程占着时，改用空闲高端口（crm-ci-443#1）。
# 起因：#172、#177 的 e2e 两次在同一台 runner 上看到 443 被 outbound-proxy 进程占着，crm update 按约定"不替别人停"、不启动，
# 主流程等不到 crm-app 健康（问题索引"runner 443 被占"第 2 次）。不碰 runner 上的进程、不跳过主流程。
#
#   ci-web-ports.sh pick                        打印"HTTP端口 HTTPS端口"：80、443 都空着就是"80 443"，否则挑一对空闲高端口；
#                                               被占时把占用的进程打到标准错误（诊断）
#   ci-web-ports.sh patch <crm目录> <HTTP> <HTTPS>  只改装好的那一份（<crm目录>/compose.public.yml 的两行端口映射，改成 127.0.0.1:<高端口>；<crm目录>/crm 里
#                                               port_holders 查的端口），每处先核对正好一处再改，改完再核对；"80 443"时什么都不改
#
# 只给 CI 用：仓库里的 deploy/crm、deploy/compose.public.yml 不动，生产机照旧只开 80 / 443、照旧查 80 / 443 有没有人占。
set -euo pipefail

# 端口有没有人在听（ss 读不到时当作被占，不猜）
busy() {
  command -v ss >/dev/null 2>&1 || return 0
  [ -n "$(ss -ltnH "( sport = :$1 )" 2>/dev/null)" ]
}

holders() { # 诊断：谁占着（进程名要 root 才看得到，CI 里 sudo 不要密码）
  local p
  for p in "$@"; do
    busy "$p" || continue
    echo "端口 $p 被占：" >&2
    { sudo -n ss -ltnpH "( sport = :$p )" 2>/dev/null || ss -ltnH "( sport = :$p )" 2>/dev/null || echo "  （读不到 ss）"; } | sed 's/^/  /' >&2
    local pid
    for pid in $( { sudo -n ss -ltnpH "( sport = :$p )" 2>/dev/null || true; } | grep -o 'pid=[0-9]*' | cut -d= -f2 | sort -u); do
      ps -o pid=,user=,args= -p "$pid" 2>/dev/null | sed 's/^/  进程 /' >&2 || true
    done
  done
}

pick() {
  if ! busy 80 && ! busy 443; then echo "80 443"; return 0; fi
  echo "宿主机 80 / 443 有人占着，这次主流程的 web 改用空闲高端口（只在 CI；生产不受影响）" >&2
  holders 80 443
  local i h s
  for i in $(seq 0 19); do
    h=$((28080 + i * 100)); s=$((28443 + i * 100))
    if ! busy "$h" && ! busy "$s"; then echo "$h $s"; return 0; fi
  done
  echo "找不到空闲的高端口对（28080～29980）" >&2
  return 1
}

# 把 file 里正好出现一次的 old 换成 new；不是正好一次就失败（模板改了要来改这里，不默默放过）
replace_once() { # $1 文件 $2 old $3 new
  local n
  n="$(grep -cF -- "$2" "$1" || true)"
  [ "$n" = 1 ] || { echo "$1 里「$2」出现 $n 次（应正好 1 次），不改" >&2; return 1; }
  OLD="$2" NEW="$3" perl -0pi -e 's/\Q$ENV{OLD}\E/$ENV{NEW}/' "$1"
  [ "$(grep -cF -- "$3" "$1" || true)" -ge 1 ] || { echo "$1 改完没找到「$3」" >&2; return 1; }
}

patch() { # $1 crm 目录 $2 HTTP $3 HTTPS
  local home=$1 h=$2 s=$3
  [[ "$h" =~ ^[0-9]+$ && "$s" =~ ^[0-9]+$ ]] || { echo "端口要是数字：$h $s" >&2; return 1; }
  if [ "$h $s" = "80 443" ]; then echo "80、443 空着，不改"; return 0; fi
  # 映射到本机地址（127.0.0.1）：crm 的对外端口核对（B8-5，check_resolved）只许 web 把 80、443 原样对外，别的端口只能映射到本机；
  # 改成 0.0.0.0:<高端口> 会被它拒、主流程起不来。主流程只从本机访问 web，用不着对外
  replace_once "$home/compose.public.yml" '"0.0.0.0:80:80"' "\"127.0.0.1:$h:80\""
  replace_once "$home/compose.public.yml" '"0.0.0.0:443:443"' "\"127.0.0.1:$s:443\""
  replace_once "$home/crm" '  for p in 80 443; do' "  for p in $h $s; do"
  replace_once "$home/crm" '/:(80|443)->/' "/:($h|$s)->/"
  echo "已改（只在这台 CI 机器装好的 $home）：web 改听本机 127.0.0.1 的 $h → 80、$s → 443，port_holders 查 $h、$s"
}

case "${1:-}" in
  pick) pick ;;
  patch) [ $# = 4 ] || { echo "用法：$0 patch <crm目录> <HTTP> <HTTPS>" >&2; exit 2; }; patch "$2" "$3" "$4" ;;
  *) echo "用法：$0 pick | patch <crm目录> <HTTP> <HTTPS>" >&2; exit 2 ;;
esac
