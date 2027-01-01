<!-- 遗留（项目索引第 9 节）：crm-batch-b#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-batch-b#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】恢复核对页"终态失败被挡"的原因英文界面仍显示中文。`RestoreCheckPage` 的 `failedBlockedReason` 照显示后端中文（查回对不上 / TopUP 已付款） | 代码走查发现（#327 做出金退回原因码时）；要改同样给码：`RestoreCheckService` 用 `refundBlockError` 的码输出 `failedBlockedCode`，前端复用 `funds.refundBlocked.<码>` |
| 2 | 【C 未修】划转详情改成字段列表后少了子单和几个时间字段。#327 审查 🟡1 后半段：以前整段原始数据里能看到的 `children`、`unknownAtUtc`、`sentAtUtc`、`walletKind`，字段列表里没有了 | 要不要补回、怎么展示（子单列表）下次动划转详情时一起定 |
| 3 | 【D 未修】恢复核对下结论时没有客户的出金单会把看全部的员工判成范围外。#327 审查 🟢3：`RestoreCheckService` 按客户判数据范围，出金单没有客户时（只在造数据时出现），看全部范围的员工也被判成范围外 | 记录；真实出金单都有客户 |
