#!/usr/bin/env bash
# CI 的 e2e job 用（crm-e2e-job-time#1）：装 age（备份加密，deploy/crm 的测试和生产机备份主流程用真的 age 加解密）。
# 以前是 sudo apt-get update && apt-get install age：#231（run 52570572835）那次镜像源慢到 25 kB/s，光这一步就 4 分钟，
# 后面整个 job 撞上 30 分钟上限被取消。改成下载上游固定版本的二进制、核对 sha256，不再 apt-get update。
# 版本和 Ubuntu 24.04 系统包一样是 1.1.1（生产机上 crm install --production 装的是系统包 age 1.1.1-1ubuntu0.24.04.x）。
# sha256 是 2026-12-29 从 GitHub 发布页下载后算的（上游发布页没有校验和文件；下载后本机核对过 age --version = v1.1.1、加解密来回一致）。
# 改版本：同时改 AGE_VERSION 和 AGE_SHA256（下载、sha256sum、试一次加解密）。
# 已经有 age（runner 镜像以后自带）也照样装这一版，免得版本跟着镜像变。下载失败、校验不对直接失败，不退回 apt。
# 用法：scripts/ci-install-age.sh（要 sudo）
set -euo pipefail
AGE_VERSION=v1.1.1
AGE_SHA256=cf16cbb108fc56e2064b00ba2b65d9fb1b8d7002ca5e38260ee1cc34f6aaa8f9
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
curl -fsSL --retry 3 --retry-all-errors --connect-timeout 10 --max-time 120 \
  -o "$tmp/age.tgz" "https://github.com/FiloSottile/age/releases/download/${AGE_VERSION}/age-${AGE_VERSION}-linux-amd64.tar.gz"
echo "${AGE_SHA256}  $tmp/age.tgz" | sha256sum -c --quiet - || { echo "age 下载包的 sha256 不对（期望 ${AGE_SHA256}）"; exit 1; }
tar -xzf "$tmp/age.tgz" -C "$tmp"
sudo install -m 0755 "$tmp/age/age" "$tmp/age/age-keygen" /usr/local/bin/
# 装完核对：版本对、能加解密来回
[ "$(/usr/local/bin/age --version)" = "$AGE_VERSION" ] || { echo "age 版本不对：$(/usr/local/bin/age --version)"; exit 1; }
key="$(/usr/local/bin/age-keygen 2>/dev/null)"
pub="$(printf '%s\n' "$key" | /usr/local/bin/age-keygen -y /dev/stdin)"
[ "$(printf 'ok' | /usr/local/bin/age -r "$pub" | /usr/local/bin/age -d -i <(printf '%s\n' "$key"))" = ok ] || { echo "age 加解密来回不一致"; exit 1; }
[ "$(command -v age)" = /usr/local/bin/age ] || { echo "PATH 里先找到的 age 不是刚装的：$(command -v age)"; exit 1; }
echo "age ${AGE_VERSION} 已装到 /usr/local/bin（sha256 核对过）"
