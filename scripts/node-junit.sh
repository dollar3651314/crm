#!/usr/bin/env bash
# 跑 node --test，每个测试文件单独出一份 JUnit 报告（node 的 JUnit 报告里没有文件名，classname 都是 "test"）：
# 报告文件名 node~<encodeURIComponent(路径)>.xml，scripts/check-coverage.mjs 靠它把用例对回文件（测试审查 🔴3）。
# 用法：scripts/node-junit.sh 报告目录 测试文件...（任何一个文件失败，最后退出码非 0）
set -euo pipefail
out=$1
shift
mkdir -p "$out"
fail=0
for f in "$@"; do
  name=$(node -e 'process.stdout.write(encodeURIComponent(process.argv[1]))' "$f")
  node --test --test-reporter=spec --test-reporter-destination=stdout --test-reporter=junit --test-reporter-destination="$out/node~$name.xml" "$f" || fail=1
done
exit $fail
