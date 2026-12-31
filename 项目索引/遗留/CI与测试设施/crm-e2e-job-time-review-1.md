<!-- 遗留（项目索引第 9 节）：crm-e2e-job-time-review#1 留下的（#248 审查 🔴0 🟡5；🟡1、🟡4、🟡5 在 #250 修掉）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-e2e-job-time-review#1 留下的（#248 审查 🔴0 🟡5；🟡1、🟡4、🟡5 在 #250 修掉）
| 来源 | 内容 | 现在 |
|---|---|---|
| #248 审查 🟡2 | 【D 未修】Playwright 缓存坏了（sha256 对不上）时，`ci-playwright.sh` 会丢掉重下 / 走 apt，但 actions/cache 同一个键已经存在，不会覆盖：坏缓存一直留着，之后每次都要重下、走 apt（变慢，不会变红） | 待补：核对失败时换键（例如键里加一段由脚本输出的"缓存可用"标记），或在缓存步骤前先核对、坏了就不恢复 |
| #248 审查 🟡3 | 【D 未修】`changes` job 的改动路径判断里没有 `scripts/ci-playwright.sh`、`scripts/ci-install-age.sh`：只改这两个脚本的 PR 不会跑 e2e / e2e-demo，脚本改坏了要到合进 staging 的 push 才发现 | 待补：把两个脚本加进 e2e 的路径 |
