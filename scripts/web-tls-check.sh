#!/usr/bin/env bash
# web 镜像的 HTTPS 配置用真 Nginx 核一遍（PR #10 测试审查 🟡7；CI 的 e2e job 在整套起来后跑，开发机也能跑）。
# 用自签证书 + CRM_DOMAIN=crm.quickcome.online 另起一个 web 容器（接在 crm-net 上，crm-app 的地址解析得到），然后核对：
#   ① nginx -t 通过；② https://域名/ 回 200，带 HSTS max-age=3600、不带 includeSubDomains / preload；
#   ③ http 任意 Host 都 301 到 https://<固定域名>（不用请求里的 Host）；④ 证书验证路径 /.well-known/acme-challenge/ 在 80 上直接回文件；
#   ⑤ 用 IP、用别的域名（SNI）握手被拒。
# 不连外网、不碰真证书；结束时删掉临时容器和临时目录。用法：scripts/web-tls-check.sh [镜像，默认 crm-web:local] [网络，默认 crm-net]
set -euo pipefail
image=${1:-crm-web:local}
net=${2:-crm-net}
domain=crm.quickcome.online
name=crm-tls-check-$$
http_port=${CRM_TLS_CHECK_HTTP:-18080}
https_port=${CRM_TLS_CHECK_HTTPS:-18443}
dir=$(mktemp -d)
cleanup() { docker rm -f "$name" >/dev/null 2>&1 || true; rm -rf "$dir"; }
trap cleanup EXIT
fail() { echo "✗ $*"; docker logs "$name" 2>&1 | tail -20 || true; exit 1; }

mkdir -p "$dir/tls" "$dir/certbot/.well-known/acme-challenge"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj "/CN=$domain" -addext "subjectAltName=DNS:$domain" \
  -keyout "$dir/tls/privkey.pem" -out "$dir/tls/fullchain.pem" 2>/dev/null
chmod 644 "$dir/tls/privkey.pem" # 容器里的 Nginx 主进程是 root，读得到；放宽只为了临时目录跨用户挂载
echo acme-ok > "$dir/certbot/.well-known/acme-challenge/t1"
chmod -R a+rX "$dir"

docker run -d --name "$name" --network "$net" -e CRM_DOMAIN="$domain" \
  -v "$dir/tls:/etc/nginx/crm-tls:ro" -v "$dir/certbot:/var/www/certbot:ro" \
  -p "127.0.0.1:$http_port:80" -p "127.0.0.1:$https_port:443" "$image" >/dev/null
up=0
for _ in $(seq 1 30); do
  if docker exec "$name" sh -c 'test -s /var/run/nginx.pid' 2>/dev/null; then up=1; break; fi
  sleep 1
done
[ "$up" = 1 ] || fail "web 容器 30 秒内没起来（没有 /var/run/nginx.pid）"
docker exec "$name" nginx -t -q || fail "nginx -t 不通过"
echo "✓ ① nginx -t 通过"

c=(curl -sS --noproxy '*' --max-time 10)
hdr=$("${c[@]}" --cacert "$dir/tls/fullchain.pem" --resolve "$domain:$https_port:127.0.0.1" -o /dev/null -D - "https://$domain:$https_port/") || fail "https://$domain/ 连不上"
grep -qE '^HTTP/[0-9.]+ 200' <<<"$hdr" || fail "https://$domain/ 不是 200：$(head -n 1 <<<"$hdr")"
hsts=$(grep -i '^strict-transport-security:' <<<"$hdr" | tr -d '\r') || fail "没有 HSTS 头"
grep -qi 'max-age=3600' <<<"$hsts" || fail "HSTS 不是 max-age=3600：$hsts"
if grep -qiE 'includesubdomains|preload' <<<"$hsts"; then fail "HSTS 不该带 includeSubDomains / preload：$hsts"; fi
echo "✓ ② https 200，$hsts"

for host in "$domain" 127.0.0.1 evil.example; do
  hdr=$("${c[@]}" -o /dev/null -D - -H "Host: $host" "http://127.0.0.1:$http_port/a/b?x=1") || fail "http（Host: $host）连不上"
  grep -qE '^HTTP/[0-9.]+ 301' <<<"$hdr" || fail "http（Host: $host）不是 301"
  loc=$(grep -i '^location:' <<<"$hdr" | tr -d '\r' | cut -d' ' -f2)
  [ "$loc" = "https://$domain/a/b?x=1" ] || fail "http（Host: $host）跳到了 $loc，应跳到固定域名"
done
echo "✓ ③ http 任意 Host 都 301 到 https://$domain/…"

body=$("${c[@]}" -H "Host: $domain" "http://127.0.0.1:$http_port/.well-known/acme-challenge/t1") || fail "证书验证路径连不上"
[ "$body" = acme-ok ] || fail "证书验证路径没回文件：$body"
echo "✓ ④ 80 上的证书验证路径直接回文件"

# 只认"握手被 Nginx 拒了"：curl 退出码 35（SSL 握手失败）或报 TLS alert；连不上（7）、超时（28）等别的失败不算通过（PR #10 测试复审 🟡4）
rejected() {
  local what=$1 rc=0 err
  shift
  err=$("${c[@]}" -k -o /dev/null "$@" 2>&1) || rc=$?
  [ "$rc" != 0 ] || fail "$what 握手没被拒"
  if [ "$rc" != 35 ] && ! grep -qi 'alert' <<<"$err"; then fail "$what 失败了，但不是握手被拒（curl 退出码 $rc：$err）"; fi
}
rejected "用 IP" "https://127.0.0.1:$https_port/"
rejected "用别的域名（SNI）" --resolve "other.example:$https_port:127.0.0.1" "https://other.example:$https_port/"
echo "✓ ⑤ 用 IP、别的域名握手都被拒"
echo "web 的 HTTPS 配置核对通过（$image）"
