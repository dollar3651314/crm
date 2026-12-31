<!-- 遗留（项目索引第 9 节）：#183 审查留下的（#177 方向 B，crm-b1-review#1，低风险，上线后处理）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### #183 审查留下的（#177 方向 B，crm-b1-review#1，低风险，上线后处理）
| # | 问题 | 现状 | 建议 |
|---|---|---|---|
| 🟡1 | 【D 未修】还有 9 张引用 customer 的子表写入口没有运行时断言：`wallet`、`restriction`、`ib_node`、`kyc_application`、`customer_agreement`、`customer_note`、`customer_session`、`sales_assignment_log`、`withdraw_address_block`；`UPDATE recon_diff` 也没有 | 只靠锁顺序规则 16 / 17 静态检查，查不出"锁的是不是这位客户"；多是单客户路径 | 写入口逐个加 `CustomerLocks.requireHeld`（测试 profile 打开），夹具照样先锁客户行 |
| 🟡2 | 【D 未修】单条 `Customers.lockForUpdate` 不查顺序：只有 `lockAll` / `lockWithParent` 和本事务已锁的最大 id 比；直接先锁大 id、后锁小 id，运行时发现不了 | 现有多客户路径都走 `lockAll` / `lockWithParent`（代码走查） | `lockForUpdate` 在断言打开时也比 `maxHeld`，比已锁的小且没锁过就报 |
