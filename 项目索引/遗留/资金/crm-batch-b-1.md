<!-- 遗留（项目索引第 9 节）：crm-batch-b#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-batch-b#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 已修】恢复核对页"终态失败被挡"的原因英文界面仍显示中文。`RestoreCheckPage` 的 `failedBlockedReason` 照显示后端中文（查回对不上 / TopUP 已付款） | 代码走查发现（#327 做出金退回原因码时）；要改同样给码：`RestoreCheckService` 用 `refundBlockError` 的码输出 `failedBlockedCode`，前端复用 `funds.refundBlocked.<码>`。**已修（#340，#327 审查 🟡4）**：`RestoreCheckService` 另回 `failedBlockedCode`、`failedBlockedDiff`，页面按 `funds.refundBlocked.<码>` 翻译 |
| 2 | 【C 未修】划转详情改成字段列表后少了子单和几个时间字段。#327 审查 🟡1 后半段：以前整段原始数据里能看到的 `children`、`unknownAtUtc`、`sentAtUtc`、`walletKind`，字段列表里没有了 | 要不要补回、怎么展示（子单列表）下次动划转详情时一起定 |
| 3 | 【D 未修】恢复核对下结论时没有客户的出金单会把看全部的员工判成范围外。#327 审查 🟢3：`RestoreCheckService` 按客户判数据范围，出金单没有客户时（只在造数据时出现），看全部范围的员工也被判成范围外 | 记录；真实出金单都有客户 |
| 4 | 【B 已修】#327 审查要下个 PR 修的几条已修。🟡2 出金详情逐格断言；🟡3 退回被拒 9 个原因码逐个断言、恢复核对带差异号，加机器检查原因码和中英文键一一对应；🟡5 四个页面报错按"资金"口径；🟢1 去掉"不能退回：……，不能退回"；🟢2 划转详情确实回了 MT5 成交号 | **已修（#340，crm-batch-b#1）**：`FundsPage.test` 逐格断言 `withdrawFields`（去掉地址、状态不明时间都红）；`WithdrawalPayoutErrorsDbTest.blockedEach` 8 个码（PAID_DIFF 在 `TopUpPayoutReconTest`）逐个断言详情码、409 原因码、不改单、钱包不动、不记审计；`RestoreCheckTest` 断言差异号；新机器检查 `arch/RefundBlockedKeysTest`（后端 `RB_` 常量 ↔ `err.WITHDRAW_REFUND_BLOCKED_<码>`、`funds.refundBlocked.<码>` 中英文，带必拦自测）；`FundLedger`、`ReconDiffPage`、`RestoreCheckPage`（孤儿卡片）、`CustomerPage`（客户划转详情）各一条 `funds.err.STATE_CHANGED` 用例；🟢2 没删字段，`TransferChildManualDbTest` 断言详情回 `mt5Deal`（审查说后端不回，实际 `TransferService.detail` 回了） |
| 5 | 【B 已修】~~退回被拒原因码的机器检查能被绕过~~。#340 审查 crm-review#65 🟡1：`RefundBlockedKeysTest` 靠反射读 `RB_` 字符串常量收码，原因码用字符串拼出来传进去就拦不住 | **#PRNUM 已改**：原因码改成枚举 `WithdrawalPayoutService.RefundBlockCode`，`refundBlocked`、`RefundInfo`、`RefundBlock` 只收枚举；`RefundBlockedKeysTest.codesAreEnumOnly` 再核这几处的参数 / 字段类型，带必拦自测（改回字符串三处都报、一处都认不出报检查失效） |
| 6 | 【C 未修】恢复核对页和出金详情里的对账差异号是纯文本，点不开。#340 审查 crm-review#65 🟡2 | 要跳到对账差异页并按差异号定位；差异页现在没有按号打开的入口，要前后端一起加 |
| 7 | 【D 未修】`TransferChildManualDbTest.manualChildRecheckedByRound` 手抄了一份 `FundManualTodoSource` 的待办 SQL。#340 审查 crm-review#65 🟢2 | 以后改待办口径时用例不会跟着变。要改就让 `FundManualTodoSource` 开一个"只数这一张"的方法给用例调 |
