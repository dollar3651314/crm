#!/usr/bin/env bash
# e2e 失败时上传 Playwright trace 之前用（PR #8 运维安全 🟡1）：trace.zip 里记着每个请求的请求头，带测试管理员令牌的用例万一开了 trace，令牌就进了 artifact。
# 在给定目录里逐个文件找令牌原文（zip 解开逐个成员找），找到就删掉整个文件，最后列出删了哪些（只列路径，不打印令牌）。
# 令牌从环境变量 CRM_E2E_TEST_ADMIN_TOKEN 取；没有令牌时分不清哪些文件带着它，所有 trace 一律删掉。
# 用法：CRM_E2E_TEST_ADMIN_TOKEN=… scripts/scrub-traces.sh <目录>
set -euo pipefail
dir=${1:?目录}
[ -d "$dir" ] || { echo "没有 $dir，不用处理"; exit 0; }
python3 - "$dir" <<'PY'
import os, sys, zipfile
root = sys.argv[1]
tok = os.environ.get("CRM_E2E_TEST_ADMIN_TOKEN", "").encode()
def has(path):
    if not tok:
        return path.endswith(".zip") or "trace" in os.path.basename(path)
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as z:
            return any(tok in z.read(n) for n in z.namelist())
    with open(path, "rb") as f:
        return tok in f.read()
removed = []
for d, _, files in os.walk(root):
    for name in files:
        p = os.path.join(d, name)
        if has(p):
            os.remove(p)
            removed.append(p)
print(("删掉含测试管理员令牌的文件：" + "、".join(removed)) if removed else "没有文件含测试管理员令牌")
PY
