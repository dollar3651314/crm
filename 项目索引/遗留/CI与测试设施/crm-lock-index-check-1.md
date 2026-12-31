<!-- 遗留（项目索引第 9 节）：crm-lock-index-check#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-lock-index-check#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】`check-lock-index` 只数二级索引：只有一个能用的二级索引、但优化器可能为 `ORDER BY id` 改走 PRIMARY 的（#186 `ApprovalRepo` 那种）不报 | 要报得加"ORDER BY 主键 + 只有一个二级索引"规则，误报会多，先记 |
| 2 | 【D 未修】条件列是变量或别的文件的常量拼出来的，`check-lock-index` 认不全（会少报） | 现在 90 条里没有这种；文件头已写明 |
| 3 | 【D 未修】新增的 6 个 `LockIndexPlanDbTest` 各起一套 Spring 上下文（每个包一个，常量是包内可见的），CI backend 多约 30～60 秒 | 要省得把用例并进各包现有的 Spring 测试类 |
