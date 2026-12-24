#!/usr/bin/env bash
# web 镜像的 HTTPS 配置用真 Nginx 核一遍（PR #10 测试审查 🟡7；CI 的 e2e job 在整套起来后跑，开发机也能跑）。
# 用自签证书 + CRM_DOMAIN=crm.quickcome.online 另起一个 web 容器（接在 crm-net 上，crm-app 的地址解析得到），然后核对：
#   ① nginx -t 通过；② https://域名/ 回 200，带 HSTS max-age=3600、不带 includeSubDomains / preload；
#   ③ http 任意 Host 都 301 到 https://<固定域名>（不用请求里的 Host）；④ 证书验证路径 /.well-known/acme-challenge/ 在 80 上直接回文件；
#   ⑤ 用 IP、用别的域名（SNI）握手被拒；
#   ⑦ 还没有证书时（第 8 批 B8-1 主流程发现 web 起不来）：另起一个不挂证书的容器，nginx -t 通过、80 回 503、证书验证路径回文件、健康检查 /healthz 200；
#   ⑧ /actuator 对外 404、后台页面带 CSP（第 8 批 B8-5）；
#   ⑥ HTTP/2（PR #29 第 4 轮 🔴1）：不带 Content-Length 的 POST（请求体用 DATA 帧送）没登录时后台、证件上传都立刻 401 + JSON，
#      不转给 crm-app、不读请求体；HTTP/2 的 GET 照常（/api/ping 200；有 CRM_E2E_TEST_ADMIN_TOKEN 时测试管理员 GET /api/admin/me 200）。
# 不连外网、不碰真证书；结束时删掉临时容器和临时目录。用法：scripts/web-tls-check.sh [镜像，默认 crm-web:local] [网络，默认 crm-net]
set -euo pipefail
image=${1:-crm-web:local}
net=${2:-crm-net}
domain=crm.quickcome.online
name=crm-tls-check-$$
http_port=${CRM_TLS_CHECK_HTTP:-18080}
https_port=${CRM_TLS_CHECK_HTTPS:-18443}
dir=$(mktemp -d)
cleanup() { docker rm -f "$name" "$name-nocert" >/dev/null 2>&1 || true; rm -rf "$dir"; }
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
# ⑥ HTTP/2：用 node 的 http2 客户端发 POST，不带 Content-Length（请求体走 DATA 帧），送一部分后停住不结束——
#   修复前 Nginx 把它当"不带请求体"，不问会话、等着读完请求体（15 秒读超时）；修复后读请求体之前就 401。所以"5 秒内收到 Nginx 自己回的 401"才算过：
#   证件上传修复前也是 401，但那是转到 crm-app 后 KycUploadGuard 回的（Nginx 的名额没计数），带 crm-app 加的 X-Trace-Id 响应头，Nginx 自己回的没有。
h2post() { # 路径 先送的字节数 期望的 code
  local path=$1 n=$2 want=$3 out
  # shellcheck disable=SC2016 # 单引号里是 node 的代码，$ 不该由 bash 展开
  out=$(node -e '
    const h2 = require("node:http2"); const fs = require("node:fs");
    const [ca, host, port, path, n] = process.argv.slice(1);
    const s = h2.connect(`https://127.0.0.1:${port}`, { ca: fs.readFileSync(ca), servername: host });
    s.on("error", (e) => { console.log(`连接出错 ${e.message}`); process.exit(0); });
    const t0 = Date.now();
    const r = s.request({ ":method": "POST", ":path": path, ":authority": host, "content-type": "application/json" });
    r.write(Buffer.alloc(Number(n), 97)); // 不 end()：请求体没送完、也没有 Content-Length
    let status = 0, body = "", from = "Nginx";
    r.on("response", (h) => { status = h[":status"]; if (h["x-trace-id"]) from = "crm-app"; });
    r.on("data", (d) => { body += d; });
    r.on("end", () => { console.log(`${status} ${from} ${Date.now() - t0} ${body}`); s.destroy(); process.exit(0); });
    r.on("error", (e) => { console.log(`${status || "出错"} ${Date.now() - t0} ${e.message} ${body}`); s.destroy(); process.exit(0); });
    setTimeout(() => { console.log(`超时 ${Date.now() - t0} 5 秒内没有回应`); s.destroy(); process.exit(0); }, 5000);
  ' "$dir/tls/fullchain.pem" "$domain" "$https_port" "$path" "$n") || fail "HTTP/2 POST $path：node 没跑起来"
  local code=${out%% *} who
  who=$(cut -d' ' -f2 <<<"$out")
  if [ "$code" != 401 ] || [ "$who" != Nginx ]; then echo "  ✗ HTTP/2 不带长度的 POST $path（先送 $n 字节后停住，没登录）应在 5 秒内由 Nginx 回 401，实际：$(head -c 300 <<<"$out")"; h2bad=1; return; fi
  grep -q "\"code\":\"$want\"" <<<"$out" || { echo "  ✗ HTTP/2 POST $path 的 401 不是 $want：$(head -c 300 <<<"$out")"; h2bad=1; }
}
h2bad=0
h2post /api/admin/staff 30000 UNAUTHORIZED
h2post /api/portal/kyc 30000 NOT_SIGNED_IN
h2post /api/portal/e2e-no-such-api 30000 NOT_SIGNED_IN
[ "$h2bad" = 0 ] || fail "HTTP/2 不带长度的 POST 没被挡在读请求体之前（http.conf 的 \$crm_has_body 要把非 HTTP/1.x 当成带请求体）"
h2=("${c[@]}" --http2 --cacert "$dir/tls/fullchain.pem" --resolve "$domain:$https_port:127.0.0.1")
ver=$("${h2[@]}" -o /dev/null -w '%{http_code} %{http_version}' "https://$domain:$https_port/api/ping") || fail "HTTP/2 GET /api/ping 连不上"
[ "$ver" = "200 2" ] || fail "HTTP/2 GET /api/ping 应为 200（HTTP/2），实际 $ver"
if [ -n "${CRM_E2E_TEST_ADMIN_TOKEN:-}" ]; then
  ver=$("${h2[@]}" -o /dev/null -w '%{http_code} %{http_version}' -H "X-Crm-Test-Admin: $CRM_E2E_TEST_ADMIN_TOKEN" "https://$domain:$https_port/api/admin/me") || fail "HTTP/2 GET /api/admin/me 连不上"
  [ "$ver" = "200 2" ] || fail "HTTP/2 测试管理员 GET /api/admin/me 应为 200，实际 $ver（HTTP/2 下 GET 也问会话，这里不该被挡）"
  me="，测试管理员 GET /api/admin/me 200"
elif [ -n "${CI:-}" ]; then
  fail "CI 上要有 CRM_E2E_TEST_ADMIN_TOKEN（HTTP/2 下测试管理员 GET 那条不能跳过）"
else
  me="（本机没给 CRM_E2E_TEST_ADMIN_TOKEN，测试管理员那条没跑）"
fi
echo "✓ ⑥ HTTP/2 不带长度、送了一半的 POST 没登录 5 秒内 401（后台、证件上传、门户其余接口），GET /api/ping 200$me"
# ⑧ 第 8 批 B8-5（13.8 第 5 条）：/actuator 对外一律 404（Nginx 直接回，不落到门户首页的 200）；/api/ 下冒充的 actuator 路径到 crm-app 也不是 200；
#   后台页面带 CSP（frame-ancestors 'none'），HSTS 在 ② 已核
for path in /actuator/env /actuator/health /actuator /actuator/heapdump; do
  code=$("${c[@]}" --cacert "$dir/tls/fullchain.pem" --resolve "$domain:$https_port:127.0.0.1" -o /dev/null -w '%{http_code}' "https://$domain:$https_port$path") || fail "$path 连不上"
  [ "$code" = 404 ] || fail "公网访问 $path 应为 404，实际 $code"
done
code=$("${c[@]}" --cacert "$dir/tls/fullchain.pem" --resolve "$domain:$https_port:127.0.0.1" -o /dev/null -w '%{http_code}' "https://$domain:$https_port/api/actuator/env") || fail "/api/actuator/env 连不上"
[ "$code" != 200 ] || fail "/api/actuator/env 不该是 200"
hdr=$("${c[@]}" --cacert "$dir/tls/fullchain.pem" --resolve "$domain:$https_port:127.0.0.1" -o /dev/null -D - "https://$domain:$https_port/admin/") || fail "/admin/ 连不上"
grep -i '^content-security-policy:' <<<"$hdr" | grep -q "frame-ancestors 'none'" || fail "/admin/ 没有带 frame-ancestors 'none' 的 CSP"
echo "✓ ⑧ /actuator 对外 404（env、health、heapdump），/api/actuator/env 不是 200（$code），/admin/ 带 CSP"
# ⑦ 还没有证书：生产机、测试服第一次起来时就是这样（certbot 要靠这时的 80 拿证书）。修复前 Nginx 报 unknown "crm_auth_code" variable、一直重启
docker run -d --name "$name-nocert" --network "$net" -e CRM_DOMAIN="$domain" -v "$dir/certbot:/var/www/certbot:ro" \
  -p "127.0.0.1:$((http_port + 1)):80" "$image" >/dev/null
up=0
for _ in $(seq 1 30); do
  if docker exec "$name-nocert" sh -c 'test -s /var/run/nginx.pid' 2>/dev/null; then up=1; break; fi
  sleep 1
done
[ "$up" = 1 ] || { docker logs "$name-nocert" 2>&1 | tail -20; fail "没有证书时 web 容器 30 秒内没起来"; }
docker exec "$name-nocert" nginx -t -q || fail "没有证书时 nginx -t 不通过"
code=$("${c[@]}" -o /dev/null -w '%{http_code}' -H "Host: $domain" "http://127.0.0.1:$((http_port + 1))/login") || fail "没有证书时 80 连不上"
[ "$code" = 503 ] || fail "没有证书时 80 应回 503，实际 $code"
body=$("${c[@]}" -H "Host: $domain" "http://127.0.0.1:$((http_port + 1))/.well-known/acme-challenge/t1") || fail "没有证书时证书验证路径连不上"
[ "$body" = acme-ok ] || fail "没有证书时证书验证路径没回文件：$body"
docker exec "$name-nocert" wget -q -O /dev/null -T 3 http://127.0.0.1:8079/healthz || fail "没有证书时健康检查 /healthz 不通"
echo "✓ ⑦ 还没有证书：nginx -t 通过、80 回 503、证书验证路径回文件、/healthz 通"
echo "web 的 HTTPS 配置核对通过（$image）"
