#!/usr/bin/env bash
# CI 的 e2e、e2e-demo job 用（crm-e2e-job-time#1；在 e2e/ 目录里、npm ci 之后跑）：装 Playwright 的 chromium 和它缺的系统包（库 + 字体）。
# 以前是 npx playwright install --with-deps chromium：每次都 apt-get update + apt-get install，#231（run 52570572835）镜像源慢时这一步 4.5 分钟。
# 现在（浏览器和系统包的 .deb 由 ci.yml 的 actions/cache 缓存，键 = runner 镜像版本 + e2e/package-lock.json）：
#   ① npx playwright install chromium（缓存命中时只核对、不下载）；
#   ② 缺哪些系统包问 Playwright 自己：npx playwright install-deps --dry-run chromium（内部是 apt-get install -s，只读本机包列表、不联网），
#      和 --with-deps 同一张清单，字体（中日文、emoji）也在里面——#238 第一版只用 ldd 查库，漏了字体，排版用例红 8 个；
#   ③ 缺的话先用缓存里的 .deb 装（dpkg -i，不 apt-get update），装完再问一次；
#   ④ 还缺（缓存没命中、镜像换了版本）才 apt-get update，**只装缺的那几个包**（不像 install-deps 那样把整张清单再 install 一遍——
#      那会把已装的包顺手升级，#238 第二版缓存里混进了 libasound2 的升级包，下次 dpkg -i 因包之间的先后关系装不上），
#      把这次新下载的 .deb 存进缓存目录，下次 ③ 就够了；装完还缺就失败。
#   装完核对用 dpkg-query 看"原来缺的那几个"是不是都装上了，不再问一次 dry-run：apt-get update 之后包列表变新，
#   dry-run（apt-get install -s）会把"已装、但有新版本"的包也算成要装（#238 第三版就这样误报"装完还缺 dbus、libasound2…"）。
# 用法：cd e2e && ../scripts/ci-playwright.sh
set -euo pipefail
DEBS="$HOME/.cache/ci-playwright-debs"   # 和 ci.yml 缓存的路径一致
mkdir -p "$DEBS"
npx playwright install chromium

# 缺的系统包，一行一个；全有输出空；问不出来（apt 状态坏了等）直接失败
missing_pkgs() {
  local out
  out="$(npx playwright install-deps --dry-run chromium 2>&1 || true)"
  if grep -q 'All system dependencies are installed' <<<"$out"; then return 0; fi
  if ! grep -q '^Missing system dependencies' <<<"$out"; then
    printf '%s\n' "$out" >&2
    echo "问不出缺哪些系统包（上面是 playwright install-deps --dry-run 的输出）" >&2
    return 1
  fi
  awk '/^Missing system dependencies/ { f = 1; next } f && /^  [a-z0-9]/ { print $1 }' <<<"$out"
}

# 参数里的包哪些还没装上（一行一个；都装上了输出空）
not_installed() {
  local p
  for p in "$@"; do
    dpkg-query -W -f='${Status}' "$p" 2>/dev/null | grep -q 'install ok installed' || echo "$p"
  done
}

missing="$(missing_pkgs)"
if [ -z "$missing" ]; then echo "Playwright 要的系统包都在，不跑 apt"; exit 0; fi
echo "缺 $(wc -l <<<"$missing") 个系统包：$(tr '\n' ' ' <<<"$missing")"

if compgen -G "$DEBS/*.deb" >/dev/null; then
  echo "用缓存里的 $(ls "$DEBS"/*.deb | wc -l) 个 .deb 装（不 apt-get update）"
  # shellcheck disable=SC2086
  if sudo dpkg -i "$DEBS"/*.deb >/dev/null; then
    left="$(not_installed $missing)"
    if [ -z "$left" ]; then echo "系统包已从缓存装齐"; exit 0; fi
    echo "缓存装完还缺：$(tr '\n' ' ' <<<"$left")"
  else
    echo "缓存里的 .deb 没装上，下面走 apt（先修好 dpkg 的状态）"
  fi
fi

echo "缓存没有或不够：apt-get update，只装缺的包，装完存 .deb 给下次"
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
rm -f "$DEBS"/*.deb
comm -13 "$before" <({ ls /var/cache/apt/archives/*.deb 2>/dev/null || true; } | sort) | while read -r f; do cp "$f" "$DEBS/"; done
rm -f "$before"
echo "存了 $(ls "$DEBS"/*.deb 2>/dev/null | wc -l) 个 .deb 到 $DEBS"
