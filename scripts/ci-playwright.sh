#!/usr/bin/env bash
# CI 的 e2e、e2e-demo job 用（crm-e2e-job-time#1；在 e2e/ 目录里、npm ci 之后跑）：装 Playwright 的 chromium。
# 以前是 npx playwright install --with-deps chromium：每次都 apt-get update + 装系统库，#231（run 52570572835）镜像源慢时这一步 4.5 分钟。
# 现在：① 浏览器本身由 ci.yml 的 actions/cache 按 e2e/package-lock.json 缓存（命中时 install 只核对、不下载）；
#       ② 系统库：runner 镜像（ubuntu-24.04，自带 Chrome）一般都有；用 ldd 查浏览器目录里每个可执行文件和 .so，有"not found"才走
#          npx playwright install-deps chromium（还是 apt），一个不缺就不碰 apt。查不出来的缺库，浏览器启动时 Playwright 会直接报错、用例红，不会静默跳过。
# 用法：cd e2e && ../scripts/ci-playwright.sh
set -euo pipefail
npx playwright install chromium
dir="$HOME/.cache/ms-playwright"   # 和 ci.yml 缓存的路径一致（Playwright 在 Linux 上的默认位置）
[ -d "$dir" ] || { echo "装完了却找不到浏览器目录 $dir"; exit 1; }
missing="$(find "$dir" -type f \( -perm -u+x -o -name '*.so*' \) -print0 | xargs -0 -r ldd 2>/dev/null | grep 'not found' | sort -u || true)"
if [ -n "$missing" ]; then
  echo "浏览器缺系统库，用 apt 装（npx playwright install-deps chromium）："
  echo "$missing"
  npx playwright install-deps chromium   # 和以前的 --with-deps 一样，它自己用 sudo 调 apt
  left="$(find "$dir" -type f \( -perm -u+x -o -name '*.so*' \) -print0 | xargs -0 -r ldd 2>/dev/null | grep 'not found' | sort -u || true)"
  [ -z "$left" ] || { echo "装完系统库还缺："; echo "$left"; exit 1; }
else
  echo "浏览器要的系统库都在，不跑 apt"
fi
