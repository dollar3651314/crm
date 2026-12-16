# B3-2 钱包核心 · AC 对照

任务书 B3-2 明确写：**"本块没有直接的 AC，完成表按'技术方案 5.x 第几点 → 用例'写；契约 A 全绿。"** 因此本块不新增、不修改 `验收对照/对照表.json`（该表的 AC 是需求条目，B3-2 是 B3-3～B3-7 的公共底座）。

| 合同 / 技术方案 | 本块对应 | 证明 |
|---|---|---|
| 契约测试 A | `WalletOps` 六个函数、事务、异常、返回值、流水、数据库约束、并发 | `WalletOpsContractTest`（15）、`WalletOpsTxContractTest`（4）、`WalletOpsConcurrencyContractTest`（3），共 22 条全绿 |
| `05-资金与钱包` 5.1 | `fund_tx`、类型、按类型的迁移表、每次状态变化同事务审计 | `FundTxDbTest#createDeposit`、`#transferStateMachine`、`#parentStateMachine`、`#depositHasNoTransition`、`#transitionWritesAudit`、`#transitionRollsBackWithCaller` |
| `05-资金与钱包` 5.2 | 请求编号唯一键、撞键回滚后新事务查、内容一致返回第一次、不一致"请求编号已用过"、提交人隔离 | `FundTxDbTest#sameRequestSameContentReturnsFirst`、`#sameRequestDifferentContentRejected`、`#differentSubmittersSameRequestAreIndependent`、`#sameRequestConcurrentOnlyOne` |
| `05-资金与钱包` 5.3 | credit / freeze / unfreeze / settleFrozen / claw / debit、欠款、流水、站内信、数据库约束 | 见 `完成表-B3-2.md` 5.3 各行；另 `WalletDebtNoticeDbTest#creditRepaysDebtAndNotifies`、`#databaseConstraintsRejectBadRows` |
| `03-数据模型` 3.10 | `fund_tx` 字段、唯一键、索引 | `FundTxDbTest#createDeposit`；迁移 `V22__fund_tx.sql` |
| 后续块的 AC | B3-3 入金回调、B3-5 划转、B3-6 互转使用本块的 `FundTxService` / `WalletOps` | 本块不冒充完成；B3-3 起在自己的完成表登记 |
