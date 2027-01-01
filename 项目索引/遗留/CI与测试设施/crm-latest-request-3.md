<!-- 遗留（项目索引第 9 节）：crm-latest-request 系列（#323～#325） 留下的（主流程通了以后再补，C166；crm-fixlist#1 汇总写入，2027-01-01）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-latest-request 系列（#323～#325） 留下的（审查 review#45、review#46）
| 来源 | 内容 | 现在 |
|---|---|---|
| review#46 🟢 | 【D 未修】`check-latest-request` 的三处问题。① `if (!!live)` 误报；② 清理函数里把赋值写在 if 里仍能绕过；③ `useKyc`、`useAccounts` 没有"后发先至"用例 | 待排期 |
| review#45 🟢 | 【C 未修】TemplatePage 预览的转圈可能多转一会儿；AlertRecipientPage 作废时仍返回旧值。后者调用方不用这个返回值，现在无影响 | 待排期 |
