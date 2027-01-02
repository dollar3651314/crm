<!-- 遗留（项目索引第 9 节）：crm-leftover#1 留下的（PR 号占位符合并前拦，要动合并队列）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-leftover#1 留下的
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】PR 号占位符（"#" 紧跟 "PRNO"）合并前拦不住，只能合进 staging 后由 push 的 CI 报红 | `check-project-index` ⑩：PR 阶段（HEAD_REF 非空）只提醒，push 到 staging / main 才算问题——CI 分不出"PR 还在改"和"马上要合"。合并前真拦要在合并队列（agents 仓库 `工具/merge-queue.sh`，研发不改）合之前跑一遍 `HEAD_REF= node scripts/check-project-index.mjs`，交主会话定 |
