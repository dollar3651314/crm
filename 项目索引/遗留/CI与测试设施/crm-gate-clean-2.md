<!-- 遗留（项目索引第 9 节）：crm-gate-clean#2 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-gate-clean#2 留下的（#308 审查，主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】`MonitorCountCleanupTest` 宽松查找会误拦断言消息、日志、`@DisplayName` 里同时写了 DELETE 和 monitor_count 的字符串（#308 审查 🟡1） | 宽松查找要限定在 SQL 参数的位置（`update` / `prepareStatement` / `execute` 等的第一个参数）；现在仓库零命中，这条检查不在主流程上，按 C166 先记 |
| 2 | 【D 未修】`String.format("… kind LIKE '%s'", x)` / `"… kind LIKE '%s'".formatted(x)` 的 `'%s'` 被当成 `%` 开头的模式放过（#308 审查 🟡2） | 模式里有 `%s` 等格式占位符时要先当格式串处理（认不出 → 报）；现在仓库零命中，按 C166 先记 |
