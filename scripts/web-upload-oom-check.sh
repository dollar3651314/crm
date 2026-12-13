#!/usr/bin/env bash
# web（Nginx）在证件上传连发、并发时会不会被 OOM 杀（PR #28 复审；CI run 49093327289 里 web 在"单张 10 MB + 1 字节连发 4 次"时被杀）。
# 只在开发机手动跑（要 root 读宿主机的 cgroup；CI 不跑）。整套要先起来（任意 compose 项目名），它不碰整套里的 web：
# 另起一个临时 web 容器（和整套同一个网络，crm-app 的地址解析得到），内存上限和 compose.yml 一样（默认 16m，mem = memswap、没有重启策略，
# 被杀了就停在那儿看得见），然后对它的 /api/portal/kyc 发：
#   ① 连发 4 次约 30 MB（10 MB + 1 字节、10 MB、10 MB 三个文件，和 e2e 那条一样，crm-app 回 413 DOC_TOO_LARGE）；
#   ② 2 个并发 × 3 轮；③ 4 个并发 1 轮（同一个 IP 超过 2 个时修好的配置回 503 BUSY）。
# 不登录（PR #29 第 2 轮起 web 在读请求体之前先查登录，没登录的这里直接 401；要压上传本体，用 CRM_OOMCHECK_COOKIE 带一个测试环境的门户会话）。
# 每 0.2 秒读一次临时容器的 cgroup 用量（含页缓存）记最高值，结束时再读 cgroup 自己记的峰值；打印每次的 HTTP 状态、是否被 OOM 杀。
# 把条件调到最严（只在验证时这样，不改 compose.yml）：
#   --tmpfs：把 Nginx 的请求体临时目录 /var/cache/nginx/client_temp 挂成 tmpfs（写进去的字节直接算容器内存）——cgroup v1 的开发机上
#            不这样复现不出来（v1 不像 v2 那样把脏页回写卡在容器上限上）；
#   --mem 12m：把上限再调低。
# 用法：sudo scripts/web-upload-oom-check.sh <web 镜像> <网络> [--tmpfs] [--mem 16m]
#      sudo scripts/web-upload-oom-check.sh <web 镜像> <网络> --path <路径> [--conns 24] [--bytes 1040000] [--hold 20] [--drip 秒] [--ips 1] [--tmpfs] [--mem 16m]
#      sudo scripts/web-upload-oom-check.sh <web 镜像> <网络> --half-header [--tls [--h2]] [--conns 2000] [--line 1900] [--lines 3] [--hold 30] [--drip 5] [--mem 16m]
# --path 换成"挂住的连接"（PR #29 第 2 轮 🔴1、🟡2）：同时开 --conns 个连接 POST 到 <路径>，请求头声明的长度比实际送的多 1 字节，
#   每个送 --bytes 字节后停住（--drip N：之后每 N 秒再送 1 个字节，模拟"慢慢传"，声明的长度相应加上这些字节，挂满也送不完），挂 --hold 秒；期间每 0.2 秒采样内存，
#   挂到一半时发一个正常请求（探针；--ips 大于 1 时从另一个地址发）看还进不进得去。最后打印每个连接收到的状态码和在第几秒收到（"-" = 挂满也没回，"关" = 没回应就断了）。
#   --ips K：连接轮流用 K 个不同的客户端地址（临时容器的 CRM_REAL_IP_FROM 设成网络网关，连接带 X-Forwarded-For: 10.77.0.x），
#   用来测"全站"上限；默认 1 个地址。路径是 /api/portal/kyc 时按 multipart 发，否则按 JSON 发。
#   CRM_OOMCHECK_COOKIE：挂住的连接带的门户会话（测试环境自己登录拿的，不要用生产的）；CRM_OOMCHECK_PROBE_COOKIE：探针带的（另一个客户）。
#   例：修复前 docker build 一份 staging 上的 web（oomt-web:before），修复后用本分支的（oomt-web:local），网络是整套的网络名
# --half-header（PR #29 第 3 轮 🟡2）："请求头没发完"的连接：同时开 --conns 个连接（默认 2000），每个发请求行 + --lines 行（默认 3）每行约 --line 字节
#   （默认 1900，要比 large_client_header_buffers 的块小，不然 Nginx 直接 400）的请求头，再发半行就停住，之后每 --drip 秒（默认 5）补 1 个字节，挂 --hold 秒。
#   这种连接还没进任何 location，limit_conn 管不到，只有 worker_connections、client_header_timeout、large_client_header_buffers 管得到。
#   用 node 开连接（一个进程开几千个；脚本会先把打开文件数上限调到 65536）。打印连上 / 被 Nginx 关掉 / 收到的回应，挂到一半时
#   还开着几个、探针（GET /api/ping）进不进得去，以及内存峰值。例：修复前 --line 7900（默认 4 × 8k），修复后 --line 1900（4 × 2k）。
#   --tls（PR #29 第 4 轮 🟡1）：临时容器按测试服的 HTTPS 配置起（自签证书、CRM_DOMAIN=crm.quickcome.online，web/tls.sh 生成 443 的 server 块，
#   和 scripts/web-tls-check.sh 一样），连接打 443：先完成 TLS 握手，再在 TLS 里发上面那种半个请求头（HTTP/1.1）。TLS 连接每个多占 OpenSSL 的
#   会话和读缓冲，比明文的贵。--tls --h2：握手时用 ALPN 选 HTTP/2，发完连接前言和 SETTINGS 后再发一个没结束的 HEADERS 帧（不带 END_HEADERS）就停住，
#   之后每 --drip 秒发一个 PING 帧（--line、--lines 不用）。探针也走 HTTPS。
# 退出码：0 = 没被杀、容器还在跑；1 = 被 OOM 杀或容器退出；2 = 用法错、环境不对。结束时删掉临时容器和临时文件。
set -euo pipefail
image=${1:-}; net=${2:-}
if [ -z "$image" ] || [ -z "$net" ]; then echo "用法：$0 <web 镜像> <网络> [--tmpfs] [--mem 16m] [--path 路径 ...]（见文件开头）" >&2; exit 2; fi
shift 2
tmpfs=0; mem=16m; path=; conns=; bytes=1040000; hold=; drip=; ips=1; half=0; line=1900; lines=3; tls=0; h2=0
num() { case "$2" in '' | *[!0-9]*) echo "$1 后面要给数字" >&2; exit 2 ;; esac; }
while [ $# -gt 0 ]; do
  case "$1" in
    --tmpfs) tmpfs=1; shift ;;
    --mem) mem=${2:?--mem 后面要给大小}; shift 2 ;;
    --path) path=${2:?--path 后面要给路径}; case "$path" in /api/*) ;; *) echo "--path 要以 /api/ 开头" >&2; exit 2 ;; esac; shift 2 ;;
    --half-header) half=1; shift ;;
    --tls) tls=1; shift ;;
    --h2) h2=1; shift ;;
    --conns | --bytes | --hold | --drip | --ips | --line | --lines) num "$1" "${2:-}"; declare "${1#--}=$2"; shift 2 ;;
    *) echo "不认识的参数：$1" >&2; exit 2 ;;
  esac
done
if [ "$half" = 1 ]; then conns=${conns:-2000}; hold=${hold:-30}; drip=${drip:-5}; else conns=${conns:-24}; hold=${hold:-20}; drip=${drip:-0}; fi
if [ "$half" = 1 ] && [ -n "$path" ]; then echo "--half-header 和 --path 只能选一个" >&2; exit 2; fi
if [ "$tls" = 1 ] && [ "$half" != 1 ]; then echo "--tls 只和 --half-header 一起用" >&2; exit 2; fi
if [ "$h2" = 1 ] && [ "$tls" != 1 ]; then echo "--h2 要和 --tls 一起用" >&2; exit 2; fi
[ "$(id -u)" = 0 ] || { echo "要用 root 跑（读宿主机的 cgroup）" >&2; exit 2; }
docker network inspect "$net" >/dev/null 2>&1 || { echo "没有网络 $net（先把整套起来）" >&2; exit 2; }
name=crm-oomcheck-$$
port=${CRM_OOMCHECK_PORT:-18089}
dir=$(mktemp -d)
sampler=
# shellcheck disable=SC2329,SC2317 # 由下一行的 trap 调用
cleanup() { [ -n "$sampler" ] && kill "$sampler" 2>/dev/null; docker rm -f "$name" >/dev/null 2>&1 || true; rm -rf "$dir"; }
trap cleanup EXIT

args=(-d --name "$name" --network "$net" --memory "$mem" --memory-swap "$mem")
domain=crm.quickcome.online
if [ "$tls" = 1 ]; then
  # 和 scripts/web-tls-check.sh 一样：自签证书挂进去，web/tls.sh 生成测试服那份 443 配置（http2 on）
  mkdir -p "$dir/tls"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj "/CN=$domain" -addext "subjectAltName=DNS:$domain" \
    -keyout "$dir/tls/privkey.pem" -out "$dir/tls/fullchain.pem" 2>/dev/null
  chmod 644 "$dir/tls/privkey.pem"; chmod -R a+rX "$dir"
  args+=(-e "CRM_DOMAIN=$domain" -v "$dir/tls:/etc/nginx/crm-tls:ro" -p "127.0.0.1:$port:443")
else
  args+=(-p "127.0.0.1:$port:80")
fi
# 多个客户端地址：经端口映射进来的连接在 Nginx 看来来自网络网关，只认网关传来的 X-Forwarded-For
if [ "$ips" -gt 1 ]; then
  gw=$(docker network inspect -f '{{range .IPAM.Config}}{{.Gateway}}{{end}}' "$net")
  [ -n "$gw" ] || { echo "读不到网络 $net 的网关" >&2; exit 2; }
  args+=(-e "CRM_REAL_IP_FROM=$gw")
fi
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
if [ -z "$cg" ] || [ ! -d "$cg" ]; then echo "找不到容器的 cgroup 目录" >&2; exit 2; fi
echo "内核 $(uname -r)，cgroup v$v；镜像 $image；上限 $mem（含交换同值）；请求体临时目录挂 tmpfs：$([ $tmpfs = 1 ] && echo 是 || echo 否)；$([ $tls = 1 ] && echo "HTTPS（$([ $h2 = 1 ] && echo HTTP/2 || echo HTTP/1.1)）" || echo 明文 80)"
echo "工作进程：$(docker exec "$name" sh -c "grep -E '^ *worker_(processes|connections)' /etc/nginx/nginx.conf | tr -s ' ' | tr '\n' ' '")"
echo "启动后用量 $(( $(cat "$cg/$cur_f") / 1024 ))KB"
# 采样：容器被杀后 cgroup 目录会消失，所以最高值写进文件
( max=0; while u=$(cat "$cg/$cur_f" 2>/dev/null); do [ "$u" -gt "$max" ] && { max=$u; echo "$max" > "$dir/max"; }; sleep 0.2; done ) &
sampler=$!

finish() { # 打印结果、判断死活
  sleep 0.5
  kill "$sampler" 2>/dev/null || true; sampler=
  peak=$(cat "$cg/$peak_f" 2>/dev/null || true)
  # 碰上限次数：内核在上限处回收过几次（页缓存被挤掉）；v1 是 failcnt（及含交换的 memsw.failcnt），v2 是 memory.events 的 max。
  # 2026-12-13 开发机（内核 6.18、cgroup v1）实测：峰值已经顶到 16384 KB 时这两个计数仍是 0，v1 上以"峰值是否到上限"为准
  if [ $v = 2 ]; then hit=$(awk '$1=="max"{print $2}' "$cg/memory.events" 2>/dev/null || true); else hit="$(cat "$cg/memory.failcnt" 2>/dev/null || echo ?) / 含交换 $(cat "$cg/memory.memsw.failcnt" 2>/dev/null || echo ?)"; fi
  sampled=$(cat "$dir/max" 2>/dev/null || echo 0)
  st=$(docker inspect -f 'OOMKilled={{.State.OOMKilled}} 状态={{.State.Status}} 退出码={{.State.ExitCode}}' "$name")
  echo "结果：$st；采样最高 $(( sampled / 1024 ))KB；cgroup 记的峰值 $([ -n "$peak" ] && echo "$(( peak / 1024 ))KB" || echo '读不到（容器已退出）')；碰上限 ${hit:-读不到} 次"
  if [ "${1:-0}" = 1 ] || ! alive; then docker logs --tail 5 "$name" 2>&1 | sed 's/^/  日志：/'; echo "✗ web（或它的工作进程）被 OOM 杀了，或者退出了"; exit 1; fi
  echo "✓ web 没被杀"
  exit 0
}
# 活着 = 容器在跑而且没有进程被 OOM 杀过：Nginx 的工作进程被内核杀了，主进程会再拉一个，容器照样"在跑"，
# 但那个进程上的连接全断了（PR #29 第 3 轮实测：修复前半个请求头的连接把工作进程挤爆，OOMKilled=true、状态 running）
alive() { [ "$(docker inspect -f '{{.State.Running}} {{.State.OOMKilled}}' "$name" 2>/dev/null)" = "true false" ]; }

if [ "$half" = 1 ]; then
  command -v node >/dev/null || { echo "--half-header 要 node" >&2; exit 2; }
  ulimit -n 65536 2>/dev/null || true
  if [ "$h2" = 1 ]; then what="HTTP/2：连接前言 + SETTINGS + 没结束的 HEADERS 帧后停住，之后每 $drip 秒一个 PING"; else what="请求行 + $lines 行约 $line 字节的请求头 + 半行后停住，之后每 $drip 秒补 1 个字节"; fi
  echo "请求头没发完的连接：$conns 个$([ $tls = 1 ] && echo "（HTTPS，先完成 TLS 握手）")，$what，挂 $hold 秒"
  node - "$port" "$conns" "$line" "$lines" "$hold" "$drip" "$tls" "$h2" "$domain" <<'NODE'
const net = require('net');
const tls = require('tls');
const http = require('http');
const https = require('https');
const [port, conns, line, lines, hold, drip, useTls, useH2] = process.argv.slice(2, 10).map(Number);
const domain = process.argv[10];
let connected = 0, failed = 0;
const answers = {};
const socks = [];
// HTTP/2 帧：9 字节帧头（长度 3、类型 1、标志 1、流号 4）+ 内容
const frame = (type, flags, stream, payload) => { const h = Buffer.alloc(9); h.writeUIntBE(payload.length, 0, 3); h[3] = type; h[4] = flags; h.writeUInt32BE(stream, 5); return Buffer.concat([h, payload]); };
const H2_START = Buffer.concat([
  Buffer.from('PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n'),
  frame(4, 0, 0, Buffer.alloc(0)), // SETTINGS
  // HEADERS（流 1，只有 END_STREAM 没有 END_HEADERS：请求头没完）：:method GET（静态表 2）、:scheme https（7）、:path /（4）
  frame(1, 0x1, 1, Buffer.from([0x82, 0x87, 0x84])),
]);
for (let i = 0; i < conns; i++) {
  const s = useTls
    ? tls.connect({ port, host: '127.0.0.1', servername: domain, rejectUnauthorized: false, ALPNProtocols: useH2 ? ['h2'] : ['http/1.1'] })
    : net.connect(port, '127.0.0.1');
  s.on(useTls ? 'secureConnect' : 'connect', () => {
    connected++; s.ok = true;
    if (useH2) { s.write(H2_START); return; }
    let h = 'GET /api/ping HTTP/1.1\r\nHost: ' + (useTls ? domain : 'oomcheck') + '\r\n';
    for (let k = 0; k < lines; k++) { const name = `X-Pad-${k}: `; h += name + 'a'.repeat(Math.max(1, line - name.length - 2)) + '\r\n'; }
    s.write(h + 'X-Last: a');
  });
  s.on('data', (d) => {
    if (useH2) { // 服务器的 SETTINGS / ACK / PING 回应不算；GOAWAY（类型 7）、RST_STREAM（3）、HEADERS（1）记下来
      for (let o = 0; o + 9 <= d.length; o += 9 + d.readUIntBE(o, 3)) { const ty = d[o + 3]; if (ty === 7 || ty === 3 || ty === 1) { const k = { 7: 'GOAWAY', 3: 'RST_STREAM', 1: 'HEADERS' }[ty]; answers[k] = (answers[k] || 0) + 1; } }
      return;
    }
    const c = d.toString('latin1').slice(9, 12); answers[c] = (answers[c] || 0) + 1; s.destroy();
  });
  s.on('error', () => { if (!s.ok) failed++; }); // 连上（或握手完成）之后的出错不算"连不上"
  socks.push(s);
}
const PING = frame(6, 0, 0, Buffer.alloc(8));
const t = setInterval(() => { for (const s of socks) if (!s.destroyed && !s.connecting) s.write(useH2 ? PING : 'a'); }, drip * 1000);
const openNow = () => socks.filter((s) => !s.destroyed && !s.readableEnded).length;
setTimeout(() => {
  const at = openNow();
  const mod = useTls ? https : http;
  mod.get({ host: '127.0.0.1', port, path: '/api/ping', timeout: 5000, servername: domain, rejectUnauthorized: false, headers: useTls ? { host: domain } : {} }, (r) => { console.log(`  第 ${hold / 2} 秒：还开着 ${at} 个；探针 GET /api/ping：${r.statusCode}`); r.resume(); })
    .on('error', (e) => console.log(`  第 ${hold / 2} 秒：还开着 ${at} 个；探针 GET /api/ping：连不上（${e.code || e.message}）`))
    .on('timeout', function () { this.destroy(new Error('5 秒没回')); });
}, (hold * 1000) / 2);
setTimeout(() => {
  clearInterval(t);
  const closedByServer = socks.filter((s) => s.readableEnded).length;
  console.log(`  连上 ${connected} 个、连不上 ${failed} 个；结束时还开着 ${openNow()} 个，被 Nginx 关掉 ${closedByServer} 个；收到的回应：${JSON.stringify(answers)}`);
  for (const s of socks) s.destroy();
  setTimeout(() => process.exit(0), 300);
}, hold * 1000);
NODE
  alive || finish 1
  finish 0
fi

if [ -n "$path" ]; then
  if [ "$path" = /api/portal/kyc ]; then
    ctype='multipart/form-data; boundary=oomcheck'
    lead=$'--oomcheck\r\nContent-Disposition: form-data; name="front"; filename="a.jpg"\r\nContent-Type: image/jpeg\r\n\r\n'
  else
    ctype='application/json'; lead='{"email":"'
  fi
  echo "挂住的连接：$conns 个 → $path，每个送 $bytes 字节后停住$([ "$drip" -gt 0 ] && echo "、之后每 $drip 秒 1 个字节")，挂 $hold 秒；客户端地址 $ips 个；带会话：$([ -n "${CRM_OOMCHECK_COOKIE:-}" ] && echo 是 || echo 否)"
  t0=$(date +%s%N)
  hang() { # 第几个
    local i=$1 xff='' ck='' start now got
    [ "$ips" -gt 1 ] && xff="X-Forwarded-For: 10.77.0.$(( i % ips + 1 ))"$'\r\n'
    [ -n "${CRM_OOMCHECK_COOKIE:-}" ] && ck="Cookie: crm_portal=$CRM_OOMCHECK_COOKIE"$'\r\n'
    exec 3<>"/dev/tcp/127.0.0.1/$port" || { echo "连不上@0" > "$dir/hang-$i"; return; }
    start=$(date +%s)
    {
      printf 'POST %s HTTP/1.1\r\nHost: oomcheck\r\nContent-Type: %s\r\nContent-Length: %d\r\n%s%s\r\n%s' "$path" "$ctype" $(( ${#lead} + bytes + 1 + (drip > 0 ? hold / drip + 1 : 0) )) "$xff" "$ck" "$lead"
      head -c "$bytes" /dev/zero | tr '\0' 'a'
    } >&3 2>/dev/null || true
    while now=$(date +%s); [ $(( now - start )) -lt "$hold" ]; do
      # 已经有回应了（被拒、被断）就不再挂；没回应就关了的记"关"（timeout 超时退出码是 124，读到连接关是 0）
      if got=$(timeout 1 head -c 12 <&3 2>/dev/null); then
        [ -n "$got" ] && got=${got#HTTP/1.1 } || got=关
        echo "$got@$(( ( $(date +%s%N) - t0 ) / 1000000000 ))" > "$dir/hang-$i"; exec 3>&-; return
      fi
      [ "$drip" -gt 0 ] && [ $(( (now - start) % drip )) = 0 ] && { printf 'a' >&3 2>/dev/null || true; }
    done
    echo "-@$hold" > "$dir/hang-$i"; exec 3>&-
  }
  pids=()
  for i in $(seq 1 "$conns"); do hang "$i" & pids+=($!); done
  sleep $(( hold / 2 ))
  probe_xff=(); [ "$ips" -gt 1 ] && probe_xff=(-H "X-Forwarded-For: 10.77.1.1")
  probe_ck=(); [ -n "${CRM_OOMCHECK_PROBE_COOKIE:-}" ] && probe_ck=(-H "Cookie: crm_portal=$CRM_OOMCHECK_PROBE_COOKIE")
  if [ "$path" = /api/portal/kyc ]; then
    { printf '\xff\xd8\xff\xe0'; head -c 2000 /dev/urandom; } > "$dir/p.jpg"
    probe=$(curl -sS --noproxy '*' --max-time 10 -o "$dir/body-probe" -w '%{http_code}' "${probe_xff[@]}" "${probe_ck[@]}" "http://127.0.0.1:$port$path" \
      -F docType=ID_CARD -F docNo=OOMCHECK2 -F expiry=2035-12-31 -F birthDate=1990-01-01 -F country=TH -F nationality=TH \
      -F "front=@$dir/p.jpg;type=image/jpeg" -F "back=@$dir/p.jpg;type=image/jpeg" 2>/dev/null || printf '（连不上）')
  else
    probe=$(curl -sS --noproxy '*' --max-time 10 -o "$dir/body-probe" -w '%{http_code}' "${probe_xff[@]}" "${probe_ck[@]}" -H 'Content-Type: application/json' \
      --data '{"email":"probe@example.test","password":"x"}' "http://127.0.0.1:$port$path" 2>/dev/null || printf '（连不上）')
  fi
  echo "  探针（第 $(( hold / 2 )) 秒、$([ "$ips" -gt 1 ] && echo "另一个地址 10.77.1.1" || echo "同一个地址")）：$probe$([ -s "$dir/body-probe" ] && printf '(%s)' "$(grep -o '"code":"[A-Z_]*"' "$dir/body-probe" | head -1 | cut -d'"' -f4)")"
  wait "${pids[@]}" 2>/dev/null || true
  res=(); for i in $(seq 1 "$conns"); do res+=("$(cat "$dir/hang-$i" 2>/dev/null || echo '?')"); done
  echo "  各连接（状态码@第几秒）：${res[*]}"
  echo "  汇总：$(printf '%s\n' "${res[@]}" | cut -d@ -f1 | sort | uniq -c | awk '{printf "%s×%s ", $2, $1}')"
  alive || finish 1
  finish 0
fi

# 三个文件：开头是 JPEG 的魔数，后面随机
mk() { { printf '\xff\xd8\xff\xe0'; head -c $(( $1 - 4 )) /dev/urandom; } > "$dir/$2"; }
mk $((10 * 1048576 + 1)) a.jpg; mk $((10 * 1048576)) b.jpg; mk $((10 * 1048576)) c.jpg
post_ck=(); [ -n "${CRM_OOMCHECK_COOKIE:-}" ] && post_ck=(-H "Cookie: crm_portal=$CRM_OOMCHECK_COOKIE")
post() {
  curl -sS --noproxy '*' --max-time 30 -o "$dir/body-$1" -w '%{http_code}' "${post_ck[@]}" "http://127.0.0.1:$port/api/portal/kyc" \
    -F docType=ID_CARD -F docNo=OOMCHECK1 -F expiry=2035-12-31 -F birthDate=1990-01-01 -F country=TH -F nationality=TH \
    -F "front=@$dir/a.jpg;type=image/jpeg" -F "back=@$dir/b.jpg;type=image/jpeg" -F "passport=@$dir/c.jpg;type=image/jpeg" 2>/dev/null || printf '（连不上）'
}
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
finish "$dead"
