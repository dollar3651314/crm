<!-- 遗留（项目索引第 9 节）：#223 审查留下的（crm-flaky-alert-review#1）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### #223 审查留下的（crm-flaky-alert-review#1）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 已修】~~`AlertRecipientLockPlanDbTest` 里"不钉索引时两种行数走的索引不同"依赖优化器~~ | **crm-lock-index-check#1 已改**：断言提示开头写明"【前提核对，不是产品回归】"，并说产品语句的两条断言已通过；没改成 assume（`check-coverage` 把测试里的跳过写法当兜底扫，assume 会被当成跳过） |
| 2 | 【D 未修】执行计划用例里的 `ANALYZE TABLE alert_recipient` 会改共用表的统计信息 | 没做：只改统计信息、不改行；钉死索引后别的用例的计划不受它影响。要彻底避免得换成自己的表（`CREATE TEMPORARY TABLE … LIKE`）做前提核对 |
| 3 | 【C 已修】~~删除路径没有 `withDeadlockRetry`~~ | **crm-lock-index-check#1 已做**：`AlertRecipientService.delete` 和添加一样死锁整个事务重来（最多 3 次） |
