#!/usr/bin/env bash
# CI 的 e2e、e2e-demo job 用（crm-e2e-job-time#1；在 e2e/ 目录里、npm ci 之后跑）：装 Playwright 的 chromium 和它缺的系统包（库 + 字体）。
# 以前是 npx playwright install --with-deps chromium：每次都 apt-get update + apt-get install，#231（run 52570572835）镜像源慢时这一步 4.5 分钟。
# 两个子命令（ci.yml 先 missing、再按结果恢复缓存、最后 install）：
#   missing：打印缺的系统包（一行一个，排好序）。问 Playwright 自己：npx playwright install-deps --dry-run chromium（内部是 apt-get install -s，
#     只读本机包列表、不联网），和 --with-deps 同一张清单，字体（中日文、emoji）也在里面——#238 第一版只用 ldd 查库，漏了字体，排版用例红 8 个。
#     ci.yml 把这张清单的哈希放进缓存键（#238 审查 🟡2：缺的包变了，旧缓存不够用，换键才会存新的）。
#   install：
#     ① 浏览器：缓存里带着上次记下的每个文件的 sha256（browsers.sha256），先核对，对不上就删掉重下（#238 审查 🟡1）；
#        再 npx playwright install chromium（命中时只核对、不下载），装完重记一份；
#     ② 缺的系统包先用缓存里的 .deb 装（dpkg -i，不 apt-get update）。装之前按缓存里的 debs.sha256 核对每个 .deb（#238 审查 🟡1），
#        对不上就整份缓存不用、走 ③；
#     ③ 还缺（缓存没命中、镜像换了版本、核对不过）才 apt-get update，**只装缺的那几个包**（不像 install-deps 那样把整张清单再 install 一遍——
#        那会把已装的包顺手升级，#238 第二版缓存里混进了 libasound2 的升级包，下次 dpkg -i 因包之间的先后关系装不上），
#        把这次新下载的 .deb 和它们的 sha256 存进缓存目录；
#     装完用 dpkg-query 核对"原来缺的那几个"都装上了，不再问 dry-run：apt-get update 之后包列表变新，dry-run 会把"已装、但有新版本"的包
#     也算成要装（#238 第三版就这样误报）；还缺就失败。
#   sha256 清单和文件放在同一份缓存里：防的是缓存损坏、半截写入，不防有人能写这个仓库的 Actions 缓存（那等于能改 ci.yml）。
#   .deb 来自 apt-get 下载时（那一次经 apt 的签名校验），之后只靠这份清单。
# 用法：cd e2e && ../scripts/ci-playwright.sh missing | install
set -euo pipefail
DEBS="$HOME/.cache/ci-playwright-debs"      # 和 ci.yml 缓存的路径一致
BROWSERS="$HOME/.cache/ms-playwright"       # 同上（Playwright 在 Linux 上的默认位置）
BROWSERS_SUM="$DEBS/browsers.sha256"

missing_pkgs() {
  local out
  out="$(npx playwright install-deps --dry-run chromium 2>&1 || true)"
  if grep -q 'All system dependencies are installed' <<<"$out"; then return 0; fi
  if ! grep -q '^Missing system dependencies' <<<"$out"; then
    printf '%s\n' "$out" >&2
    echo "问不出缺哪些系统包（上面是 playwright install-deps --dry-run 的输出）" >&2
    return 1
  fi
  awk '/^Missing system dependencies/ { f = 1; next } f && /^  [a-z0-9]/ { print $1 }' <<<"$out" | sort
}

# 参数里的包哪些还没装上（一行一个；都装上了输出空）
not_installed() {
  local p
  for p in "$@"; do
    dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q 'install ok installed' || echo "$p"
  done
}

browsers_manifest() { (cd "$BROWSERS" && find . -type f -print0 | sort -z | xargs -0 -r sha256sum); }

case "${1:-}" in
  missing) missing_pkgs; exit 0 ;;
  install) ;;
  *) echo "用法：ci-playwright.sh missing | install"; exit 2 ;;
esac

mkdir -p "$DEBS"
# ① 浏览器
if [ -d "$BROWSERS" ] && [ -n "$(ls -A "$BROWSERS" 2>/dev/null)" ]; then
  if [ -f "$BROWSERS_SUM" ] && (cd "$BROWSERS" && sha256sum -c --quiet --strict "$BROWSERS_SUM" >/dev/null 2>&1) \
     && [ "$(browsers_manifest | wc -l)" = "$(wc -l <"$BROWSERS_SUM")" ]; then
    echo "缓存里的浏览器文件和 sha256 清单一致（$(wc -l <"$BROWSERS_SUM") 个文件）"
  else
    echo "缓存里的浏览器文件和 sha256 清单对不上（或没有清单），删掉重下"
    rm -rf "$BROWSERS"
  fi
fi
npx playwright install chromium
browsers_manifest >"$BROWSERS_SUM"

# ② ③ 系统包
missing="$(missing_pkgs)"
if [ -z "$missing" ]; then echo "Playwright 要的系统包都在，不跑 apt"; exit 0; fi
echo "缺 $(wc -l <<<"$missing") 个系统包：$(tr '\n' ' ' <<<"$missing")"

if compgen -G "$DEBS/*.deb" >/dev/null; then
  if [ -f "$DEBS/debs.sha256" ] && (cd "$DEBS" && sha256sum -c --quiet --strict debs.sha256 >/dev/null 2>&1) \
     && [ "$(ls "$DEBS"/*.deb | wc -l)" = "$(wc -l <"$DEBS/debs.sha256")" ]; then
    echo "用缓存里的 $(ls "$DEBS"/*.deb | wc -l) 个 .deb 装（sha256 核对过，不 apt-get update）"
    # shellcheck disable=SC2086
    if sudo dpkg -i "$DEBS"/*.deb >/dev/null; then
      left="$(not_installed $missing)"
      if [ -z "$left" ]; then echo "系统包已从缓存装齐"; exit 0; fi
      echo "缓存装完还缺：$(tr '\n' ' ' <<<"$left")"
    else
      echo "缓存里的 .deb 没装上，下面走 apt（先修好 dpkg 的状态）"
    fi
  else
    echo "缓存里的 .deb 和 sha256 清单对不上（或没有清单），不用，走 apt"
  fi
fi

echo "缓存没有或不够：apt-get update，只装缺的包，装完存 .deb 和 sha256 给下次"
echo 'Binary::apt::APT::Keep-Downloaded-Packages "true";' | sudo tee /etc/apt/apt.conf.d/99ci-keep-debs >/dev/null
before="$(mktemp)"
{ ls /var/cache/apt/archives/*.deb 2>/dev/null || true; } | sort >"$before"
sudo apt-get update -qq
# -f：上面 dpkg -i 失败留下的半装状态一起修好
# shellcheck disable=SC2086
sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -f --no-install-recommends $missing
# shellcheck disable=SC2086
left="$(not_installed $missing)"
[ -z "$left" ] || { echo "apt 装完还缺：$(tr '\n' ' ' <<<"$left")"; exit 1; }
rm -f "$DEBS"/*.deb "$DEBS/debs.sha256"
comm -13 "$before" <({ ls /var/cache/apt/archives/*.deb 2>/dev/null || true; } | sort) | while read -r f; do cp "$f" "$DEBS/"; done
rm -f "$before"
if compgen -G "$DEBS/*.deb" >/dev/null; then (cd "$DEBS" && sha256sum -- *.deb >debs.sha256); fi
echo "存了 $(ls "$DEBS"/*.deb 2>/dev/null | wc -l) 个 .deb 到 $DEBS（带 sha256 清单）"
