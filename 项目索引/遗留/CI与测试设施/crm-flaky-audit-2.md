<!-- 遗留（项目索引第 9 节）：crm-flaky-audit#2（#321） 留下的（主流程通了以后再补，C166；crm-fixlist#1 汇总写入，2027-01-01）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-flaky-audit#2（#321） 留下的（#321 审查）
| 来源 | 内容 | 现在 |
|---|---|---|
| #321 crm-flaky-audit#2 守卫注释 / crm-review#41 建议 | 【D 未修】同一个测试类里，上一条用例留下的数据会影响下一条。症状：上一个用例交给发送线程、还没做完的任务，落进下一个用例的统计窗口 | 待排期：按条数断言的改成按本用例自己的 id / 时间段过滤，或每条前清相关表 |
| #321 crm-flaky-audit#2 守卫注释 / crm-review#41 建议 | 【D 未修】机器检查候选：测试里写不带 WHERE 的 `COUNT(*) FROM audit_log`。全表计数会把别的用例、定时任务写的审计算进去 | 待排期：加源码扫描，测试里对 audit_log 计数必须带条件 |
| #321 审查 crm-review#42 🟢1（crm-fixlist#2 从 crm-async-dispatch-1 挪来单列） | 【D 未修】DispatchIdleGuard 遇到已关闭容器的发送线程池会误报（pending 泄漏）。`destroy()` 用 `shutdownNow()`，排队里还没开始的任务被丢掉以后 pending 永远减不下来；以后哪个类加了 `@DirtiesContext`、或容器被缓存挤出去，关闭时队列里还有任务，守卫就会等满 20 秒再报红，之后的类也跟着红。测试设施误报 | 待排期：守卫跳过已关闭的线程池，或 destroy 时把 pending 清零 |
| #321 审查 crm-review#42 🟡1 | 【D 未修】e2e `portal-ib-stats.spec.ts:161` 清空筛选时时红时绿。还没有另开任务 | 待排期：另开任务查 |
