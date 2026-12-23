#!/bin/sh
# 生成 Nginx 的 server 块（第 1 批 C 第 2a 步，测试服域名，Amos 2026-12-10 批准）。nginx 镜像启动时按顺序执行 /docker-entrypoint.d/*.sh。
#   CRM_DOMAIN 空（本机、CI、经 SSH 隧道）：只听 80，和以前一样直接给站点内容。
#   CRM_DOMAIN 有值、还没有证书：80 只回答 Let's Encrypt 的验证（/.well-known/acme-challenge/），别的一律 503——不在公网上用明文收密码。
#   CRM_DOMAIN 有值、有证书（$CRM_TLS_DIR/fullchain.pem、privkey.pem，由 crm reload-web 从 /etc/letsencrypt/live/crm 拷来）：
#     80 回答验证、别的 301 跳到 https://<域名>（跳转地址写死成域名，不用请求里的 Host）；
#     443 只认这个域名：用 IP 或别的名字握手直接拒绝（ssl_reject_handshake）；HSTS 不带 includeSubDomains、不带 preload，max-age 1 小时（测试环境，改回 HTTP 时最多等 1 小时）。
# 域名写错（不是小写字母、数字、- 和 . 组成的、至少两段）就不启动。CRM_NGINX_CONF、CRM_TLS_DIR 只给 scripts/web-tls.test.mjs 换位置。
set -eu
out=${CRM_NGINX_CONF:-/etc/nginx/conf.d/default.conf}
tls=${CRM_TLS_DIR:-/etc/nginx/crm-tls}
site=/etc/nginx/crm-site.conf
d=${CRM_DOMAIN:-}
if [ -z "$d" ]; then
  printf 'server {\n  listen 80;\n  server_tokens off;\n  include %s;\n}\n' "$site" > "$out"
  echo "crm：没有 CRM_DOMAIN，只听 80（本机 / SSH 隧道）"
  exit 0
fi
case "$d" in
  *[!a-z0-9.-]* | .* | *. | *..* | -* | *.-* | *-.* ) echo "crm：CRM_DOMAIN（$d）不是合法的域名（只许小写字母、数字、- 和 .）" >&2; exit 1 ;;
esac
case "$d" in *.*) ;; *) echo "crm：CRM_DOMAIN（$d）不是完整的域名" >&2; exit 1 ;; esac
acme='  location /.well-known/acme-challenge/ {
    root /var/www/certbot;
    default_type text/plain;
  }'
if [ -s "$tls/fullchain.pem" ] && [ -s "$tls/privkey.pem" ]; then
  cat > "$out" <<CONF
server {
  listen 80 default_server;
  server_tokens off;
$acme
  location / {
    return 301 https://$d\$request_uri;
  }
}
server {
  listen 443 ssl default_server;
  ssl_reject_handshake on;
}
server {
  listen 443 ssl;
  http2 on;
  server_name $d;
  server_tokens off;
  ssl_certificate $tls/fullchain.pem;
  ssl_certificate_key $tls/privkey.pem;
  ssl_protocols TLSv1.2 TLSv1.3;
  ssl_session_cache shared:crmtls:1m;
  ssl_session_tickets off;
  add_header Strict-Transport-Security "max-age=3600" always;
  include $site;
}
CONF
  echo "crm：HTTPS 已开（$d），80 跳到 443"
else
  cat > "$out" <<CONF
server {
  listen 80 default_server;
  server_tokens off;
  charset utf-8;
  # http.conf 的 map 用到 \$crm_auth_code，它平时由站点配置（crm-site.conf）的 auth_request_set 声明；这一段不带站点配置，
  # 不在这里声明的话 Nginx 报 unknown "crm_auth_code" variable、起不来（第 8 批 B8-1 主流程在 CI 虚拟机上发现：没证书时 web 一直重启）
  set \$crm_auth_code "";
$acme
  location / {
    default_type text/plain;
    return 503 "crm: TLS certificate not installed yet / 证书还没装好\n";
  }
}
CONF
  echo "crm：$d 还没有证书：80 只回答证书验证，别的回 503"
fi
