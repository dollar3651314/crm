#!/usr/bin/env bash
# CI 用（crm-ci-dockerhub#1）：让这台一次性 runner 上的 Docker 拉 Docker Hub 镜像时先走 mirror.gcr.io（Google 的 Docker Hub 公开缓存，不花钱、不要账号），
# 缓存里没有才回 Docker Hub。原因：#300 head a3b388a3 的 prod-mainflow（run 52975378238）匿名拉 mysql / redis 撞上 Docker Hub
# "toomanyrequests: You have reached your unauthenticated pull rate limit"，crm-deploy.service 连拉 10 次都失败（runner 出口地址共用匿名额度）。
# 安全：仓库里所有第三方镜像都钉了 @sha256（scripts/check-images.mjs），走镜像源拉到的内容按 digest 核对，换不了内容。
# 只在 CI 的一次性 runner 上改 /etc/docker/daemon.json 并重启 Docker（job 开头、还没有容器时）；生产机、测试服不跑这个脚本（deploy/crm 照旧不碰 daemon.json）。
# 原有的 daemon.json 键原样保留，只加 / 覆盖 registry-mirrors。重启后核对 docker info 里有这个镜像源，没有就失败（不悄悄退回匿名拉）。
# 用法：scripts/ci-docker-mirror.sh（要 sudo；可重复跑）
set -euo pipefail
MIRROR=https://mirror.gcr.io
[[ "$MIRROR" =~ ^https://[a-z0-9.-]+$ ]] || { echo "镜像源地址不合法：$MIRROR" >&2; exit 1; }
conf=/etc/docker/daemon.json
cur='{}'
if sudo test -s "$conf"; then cur="$(sudo cat "$conf")"; fi
new="$(MIRROR="$MIRROR" python3 -c '
import json, os, sys
d = json.loads(sys.argv[1])
if not isinstance(d, dict):
    sys.exit("daemon.json 不是一个 JSON 对象")
d["registry-mirrors"] = [os.environ["MIRROR"]]
print(json.dumps(d, indent=2))
' "$cur")"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT
printf '%s\n' "$new" > "$tmp"
sudo install -m 0644 "$tmp" "$conf"
sudo systemctl restart docker
for _ in $(seq 1 30); do
  mirrors="$(docker info --format '{{json .RegistryConfig.Mirrors}}' 2>/dev/null || true)"
  if [[ "$mirrors" == *"$MIRROR"* ]]; then
    echo "Docker Hub 镜像已改走 $MIRROR（没有的回 Docker Hub）"
    exit 0
  fi
  sleep 1
done
echo "重启 Docker 后 30 秒内 docker info 里没有看到镜像源 $MIRROR" >&2
docker info >&2 || true
exit 1
