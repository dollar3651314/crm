#!/bin/sh
# 客户端 IP（PR #8 运维安全 🔴1）：只认 CRM_REAL_IP_FROM 里明确写的上一层代理（宿主机反向代理等）传来的 X-Forwarded-For。
# 空 = 谁的都不认，$remote_addr 就是直接连上来的那一端。地址写错（不是 IP 或网段）就不启动。
# 网段不能太宽（PR #8 运维安全复审 🟡2）：IPv4 比 /16、IPv6 比 /48 宽（含 0.0.0.0/0、::/0）就不启动——写了等于谁的头都认；
# 比 /24（IPv6 /64）宽的只警告。上一层代理一般是一个确切地址（例如网桥网关 172.31.250.1）。
# nginx 镜像启动时按顺序执行 /docker-entrypoint.d/*.sh；这里写 /etc/nginx/conf.d/00-real-ip.conf（http 一级）。
# CRM_REAL_IP_CONF 只给 scripts/real-ip.test.mjs 换输出位置。
set -eu
out=${CRM_REAL_IP_CONF:-/etc/nginx/conf.d/00-real-ip.conf}
: > "$out"
list=$(printf '%s' "${CRM_REAL_IP_FROM:-}" | tr ',' ' ')
[ -n "$(printf '%s' "$list" | tr -d ' ')" ] || { echo "crm：CRM_REAL_IP_FROM 为空，不认任何 X-Forwarded-For"; exit 0; }
for a in $list; do
  case "$a" in
    *[!0-9A-Fa-f:./]* | "" | */*/* | /* ) echo "crm：CRM_REAL_IP_FROM 里的 $a 不是 IP 或网段" >&2; exit 1 ;;
  esac
  case "$a" in
    */*)
      bits=${a#*/}
      case "$bits" in "" | *[!0-9]*) echo "crm：CRM_REAL_IP_FROM 里的 $a 不是 IP 或网段" >&2; exit 1 ;; esac
      case "$a" in
        *:*) min=48; warn=64; max=128 ;;
        *) min=16; warn=24; max=32 ;;
      esac
      if [ "$bits" -gt "$max" ]; then echo "crm：CRM_REAL_IP_FROM 里的 $a 不是 IP 或网段" >&2; exit 1; fi
      if [ "$bits" -lt "$min" ]; then
        echo "crm：拒绝启动：CRM_REAL_IP_FROM 里的 $a 太宽（比 /$min 宽），等于谁的 X-Forwarded-For 都认；填上一层代理的确切地址" >&2; exit 1
      fi
      if [ "$bits" -lt "$warn" ]; then echo "crm：警告：CRM_REAL_IP_FROM 里的 $a 比 /$warn 宽，这个网段里任何一台机器都能自己写客户端 IP" >&2; fi
      ;;
  esac
  printf 'set_real_ip_from %s;\n' "$a" >> "$out"
done
printf 'real_ip_header X-Forwarded-For;\nreal_ip_recursive on;\n' >> "$out"
echo "crm：只认这些代理传来的 X-Forwarded-For：$list"
