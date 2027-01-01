<!-- 遗留（项目索引第 9 节）：crm-batch-b#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-batch-b#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】恢复核对页"终态失败被挡"的原因英文界面仍显示中文。`RestoreCheckPage` 的 `failedBlockedReason` 照显示后端中文（查回对不上 / TopUP 已付款） | 代码走查发现（#PRNUM 做出金退回原因码时）；要改同样给码：`RestoreCheckService` 用 `refundBlockError` 的码输出 `failedBlockedCode`，前端复用 `funds.refundBlocked.<码>` |
