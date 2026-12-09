#!/bin/sh
# 客户端 IP（PR #8 运维安全 🔴1）：只认 CRM_REAL_IP_FROM 里明确写的上一层代理（宿主机反向代理等）传来的 X-Forwarded-For。
# 空 = 谁的都不认，$remote_addr 就是直接连上来的那一端。地址写错（不是 IP 或网段）就不启动。
# nginx 镜像启动时按顺序执行 /docker-entrypoint.d/*.sh；这里写 /etc/nginx/conf.d/00-real-ip.conf（http 一级）。
set -eu
out=/etc/nginx/conf.d/00-real-ip.conf
: > "$out"
list=$(printf '%s' "${CRM_REAL_IP_FROM:-}" | tr ',' ' ')
[ -n "$(printf '%s' "$list" | tr -d ' ')" ] || { echo "crm：CRM_REAL_IP_FROM 为空，不认任何 X-Forwarded-For"; exit 0; }
for a in $list; do
  case "$a" in
    *[!0-9A-Fa-f:./]* | "" ) echo "crm：CRM_REAL_IP_FROM 里的 $a 不是 IP 或网段" >&2; exit 1 ;;
  esac
  printf 'set_real_ip_from %s;\n' "$a" >> "$out"
done
printf 'real_ip_header X-Forwarded-For;\nreal_ip_recursive on;\n' >> "$out"
echo "crm：只认这些代理传来的 X-Forwarded-For：$list"
