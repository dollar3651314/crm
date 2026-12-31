<!-- 遗留（项目索引第 9 节）：#188 审查留下的（crm-rule15-legacy-review#1）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### #188 审查留下的（crm-rule15-legacy-review#1）
- 【D 未修】误报 / 等价变异的证据要配"能让它变红的变异"（问题索引 #188 审查 🔴1 那行，同类第 2 次）：现在靠交付前清单人工实跑；候选机器检查是证据用例登记对应变异、CI 跑变异确认红。🟡3 审查定无需改。
- 【D 未修】`EmailUniqueTest.userLockWaits` 还按 PROCESSLIST 数 `User lock`（不分锁名，等待靠 sleep 轮询）：改成按锁名数 `metadata_locks` + `LockWaits.await`（复审 #2 没要求本 PR 改）。
