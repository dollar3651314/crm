#!/usr/bin/env bash
# CI 的 e2e、e2e-demo job 用（crm-e2e-job-time#1；在 e2e/ 目录里、npm ci 之后跑）：装 Playwright 的 chromium 和它要的系统包（库 + 字体）。
# 以前是 npx playwright install --with-deps chromium：每次都 apt-get update + apt-get install，#231（run 52570572835）镜像源慢时这一步 4.5 分钟。
# 现在（浏览器和系统包的 .deb 都由 ci.yml 的 actions/cache 缓存，键 = e2e/package-lock.json + runner 镜像版本）：
#   ① npx playwright install chromium（缓存命中时只核对、不下载）；
#   ② 缺哪些系统包问 Playwright 自己：npx playwright install-deps --dry-run chromium（内部是 apt-get install -s，只读本机包列表、不联网），
#      和 --with-deps 用的是同一张清单，字体（中日文、emoji）也在里面——#238 第一版只用 ldd 查库，漏了字体，排版用例红了 8 个；
#   ③ 缺的话先用缓存里的 .deb 装（dpkg -i，不 apt-get update），装完再问一次；
#   ④ 还缺（缓存没命中、镜像换了版本）才走原来的 npx playwright install-deps chromium（apt-get update + install），
#      装完把这次下载的 .deb 存进缓存目录，下次 ③ 就够了；装完还缺就失败。
# 用法：cd e2e && ../scripts/ci-playwright.sh
set -euo pipefail
DEBS="$HOME/.cache/ci-playwright-debs"   # 和 ci.yml 缓存的路径一致
mkdir -p "$DEBS"
npx playwright install chromium

deps_ok() {
  local out
  out="$(npx playwright install-deps --dry-run chromium 2>&1)" && grep -q 'All system dependencies are installed' <<<"$out" && return 0
  printf '%s\n' "$out" | head -60
  return 1
}

if deps_ok; then echo "Playwright 要的系统包都在，不跑 apt"; exit 0; fi

if compgen -G "$DEBS/*.deb" >/dev/null; then
  echo "用缓存里的 $(ls "$DEBS"/*.deb | wc -l) 个 .deb 装（不 apt-get update）"
  sudo dpkg -i "$DEBS"/*.deb >/dev/null || echo "缓存里的 .deb 没装齐，下面走 apt"
  if deps_ok; then echo "系统包已从缓存装齐"; exit 0; fi
fi

echo "缓存没有或不够：照旧 npx playwright install-deps chromium（apt-get update + install），装完存 .deb 给下次"
# 让 apt 留下下载的 .deb（有的镜像默认装完就删）
echo 'Binary::apt::APT::Keep-Downloaded-Packages "true";' | sudo tee /etc/apt/apt.conf.d/99ci-keep-debs >/dev/null
before="$(mktemp)"
ls /var/cache/apt/archives/*.deb 2>/dev/null | sort >"$before" || true
npx playwright install-deps chromium
deps_ok || { echo "install-deps 之后还缺系统包"; exit 1; }
rm -f "$DEBS"/*.deb
comm -13 "$before" <(ls /var/cache/apt/archives/*.deb 2>/dev/null | sort) | while read -r f; do cp "$f" "$DEBS/"; done
rm -f "$before"
echo "存了 $(ls "$DEBS"/*.deb 2>/dev/null | wc -l) 个 .deb 到 $DEBS"
