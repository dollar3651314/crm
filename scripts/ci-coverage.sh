#!/usr/bin/env bash
# CI 里跑验收对照检查（basic 带 --static，coverage-run 带 --reports 目录）：先定基准表再调 scripts/check-coverage.mjs。
# 只有"origin/staging 上确实没有这张表"才跳过只能往前走；取不到 staging、读文件出错都直接失败（测试复审 🟡2）。
# 用法：scripts/ci-coverage.sh --static | --reports 目录
set -euo pipefail
base="${RUNNER_TEMP:-/tmp}/对照表-staging.json"
git rev-parse --verify -q 'origin/staging^{commit}' >/dev/null || { echo "取不到 origin/staging"; exit 1; }
if [ -z "$(git ls-tree --name-only origin/staging -- 验收对照/对照表.json)" ]; then
  echo "staging 上还没有 验收对照/对照表.json，这次不查只能往前走"
  exec node scripts/check-coverage.mjs 验收对照/对照表.json --no-base "$@"
fi
git show 'origin/staging:验收对照/对照表.json' > "$base"
exec node scripts/check-coverage.mjs 验收对照/对照表.json --base "$base" "$@"
