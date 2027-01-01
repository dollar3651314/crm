<!-- 遗留（项目索引第 9 节）：crm-batch-b#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-batch-b#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 已修】恢复核对页"终态失败被挡"的原因英文界面仍显示中文。`RestoreCheckPage` 的 `failedBlockedReason` 照显示后端中文（查回对不上 / TopUP 已付款） | 代码走查发现（#327 做出金退回原因码时）；要改同样给码：`RestoreCheckService` 用 `refundBlockError` 的码输出 `failedBlockedCode`，前端复用 `funds.refundBlocked.<码>`。**已修（#340，#327 审查 🟡4）**：`RestoreCheckService` 另回 `failedBlockedCode`、`failedBlockedDiff`，页面按 `funds.refundBlocked.<码>` 翻译 |
| 2 | 【C 未修】划转详情改成字段列表后少了子单和几个时间字段。#327 审查 🟡1 后半段：以前整段原始数据里能看到的 `children`、`unknownAtUtc`、`sentAtUtc`、`walletKind`，字段列表里没有了 | 要不要补回、怎么展示（子单列表）下次动划转详情时一起定 |
| 3 | 【D 未修】恢复核对下结论时没有客户的出金单会把看全部的员工判成范围外。#327 审查 🟢3：`RestoreCheckService` 按客户判数据范围，出金单没有客户时（只在造数据时出现），看全部范围的员工也被判成范围外 | 记录；真实出金单都有客户 |
| 4 | 【B 已修】#327 审查要下个 PR 修的几条已修。🟡2 出金详情逐格断言；🟡3 退回被拒 9 个原因码逐个断言、恢复核对带差异号，加机器检查原因码和中英文键一一对应；🟡5 四个页面报错按"资金"口径；🟢1 去掉"不能退回：……，不能退回"；🟢2 划转详情确实回了 MT5 成交号 | **已修（#340，crm-batch-b#1）**：`FundsPage.test` 逐格断言 `withdrawFields`（去掉地址、状态不明时间都红）；`WithdrawalPayoutErrorsDbTest.blockedEach` 8 个码（PAID_DIFF 在 `TopUpPayoutReconTest`）逐个断言详情码、409 原因码、不改单、钱包不动、不记审计；`RestoreCheckTest` 断言差异号；新机器检查 `arch/RefundBlockedKeysTest`（后端 `RB_` 常量 ↔ `err.WITHDRAW_REFUND_BLOCKED_<码>`、`funds.refundBlocked.<码>` 中英文，带必拦自测）；`FundLedger`、`ReconDiffPage`、`RestoreCheckPage`（孤儿卡片）、`CustomerPage`（客户划转详情）各一条 `funds.err.STATE_CHANGED` 用例；🟢2 没删字段，`TransferChildManualDbTest` 断言详情回 `mt5Deal`（审查说后端不回，实际 `TransferService.detail` 回了） |
| 5 | 【B 已修】~~退回被拒原因码的机器检查能被绕过~~。#340 审查 crm-review#65 🟡1：`RefundBlockedKeysTest` 靠反射读 `RB_` 字符串常量收码，原因码用字符串拼出来传进去就拦不住 | **#344 已改**：原因码改成枚举 `WithdrawalPayoutService.RefundBlockCode`，`refundBlocked`、`RefundInfo`、`RefundBlock` 只收枚举；`RefundBlockedKeysTest.codesAreEnumOnly` 再核这几处的参数 / 字段类型，带必拦自测（改回字符串三处都报、一处都认不出报检查失效） |
| 6 | 【C 未修】恢复核对页和出金详情里的对账差异号是纯文本，点不开。#340 审查 crm-review#65 🟡2 | 要跳到对账差异页并按差异号定位；差异页现在没有按号打开的入口，要前后端一起加 |
| 7 | 【D 未修】`TransferChildManualDbTest.manualChildRecheckedByRound` 手抄了一份 `FundManualTodoSource` 的待办 SQL。#340 审查 crm-review#65 🟢2 | 以后改待办口径时用例不会跟着变。要改就让 `FundManualTodoSource` 开一个"只数这一张"的方法给用例调 |
| 8 | 【C 未修】退回被拒原因码的类型检查能被换方法名绕过。#344 审查 crm-review#71 🟡1：新加一个不叫 `refundBlocked` 的方法，直接 `new BizException(409, "WITHDRAW_REFUND_BLOCKED", …, Map.of("reason", "NEW_" + "X"))`，`codesAreEnumOnly` 全绿（故意绕开的写法） | 建议修法：源码扫描，`"WITHDRAW_REFUND_BLOCKED"` 这个字面量只许在 `WithdrawalPayoutService.refundBlocked` 里出现（拼接、常量拆开也要拦），带必拦自测 |
| 9 | 【C 未修】同单号多笔选一笔：互转子单（TRANSFER_CHILD）不在范围。`TransferDupPickService` 只接钱包 ↔ MT5 单，互转第二段查到多笔照旧只能人工处理后标完成 / 标失败 | 资金第 4 条（Amos 01-01 定）只说入金（钱包 → MT5），主流程先做这一种；互转子单要不要同样给入口待产品定 |
| 10 | 【C 未修】复核通过时不再查一次 MT5。选的那一刻按单号查过 MT5（必须还是多笔、选的那笔在里面、金额对得上），存下其余几笔；等复核的这段时间 MT5 上又冲回或多出一笔，通过时看不到；选中的那笔在 MT5 后台已经被冲回，照样会按它记完成（#342 审查 crm-review#69 🟡3） | 审批事务里不调网关（网络调用不进事务）；要核要在通过前另加一步"刷新 MT5"或在审批详情里显示当时的快照，待定 |
| 11 | 【C 未修】选之前那几天日对账已经记下的"crm 没完成"（CRM_NOT_DONE）差异，选完后不会自动了结。单子待人工时跑过的日对账，会按单号记一条 CRM_NOT_DONE（差异页给"改判完成"）；选一笔通过后单子已完成，那条差异还开着，改判会因为单子不是失败被拒 | 财务在差异页核实后标已处理；要不要通过时顺手把同一单号的 CRM_NOT_DONE 关掉待定 |
| 12 | 【C 未修】MT5_DUP_DEAL 差异没有关闭入口：涉及钱，不能"核实后标已处理"（#342 审查 crm-review#69 🔴3，主会话定，`canClose` 不含这一类，标已处理回 409 `DIFF_METHOD`）；其余几笔不自动退款（Amos 01-01 定），多出来的钱在 MT5 上 | 关闭入口等扣回（从 MT5 扣回 / 在 crm 记一笔）一起做，待产品定 |
| 13 | 【B 已修】待复核期间"不明再查"不再查这张单、也不会自动记完成（#342 审查 crm-review#69 🟡1）：`resolveUnknown` 普通读先筛掉有待复核选择的单，`done` 锁住资金单后再判一次 | PR #342；用例 `TransferDupPickTest.resolveSkipsPendingPick` |
| 14 | 【D 未修】`GET same-no-deals` 没有按数据范围的探测用例（#342 审查 crm-review#69 🟢1）。范围探测名单按设计只收写接口，GET 由 `checkVisible` 判范围 | 记录；要补等探测名单收 GET 时一起 |
| 15 | 【C 未修】审批回 409 之后选择记录还是待复核（#342 审查 crm-review#69 🟢2）：通过时单子已被别人处理（`NOT_DUP`），审批单回 409，`transfer_dup_pick` 仍是 PENDING、`pending_key` 没清，这张单以后不能再选 | 单子已经不是待人工，不影响资金；要不要在 409 时把选择关掉（WITHDRAWN）待定 |
| 16 | 【D 已修】迁移 V81 要等 V79（#338）、V80（#343）先合（#342 审查 crm-review#69 🟢3）；staging 现在最大 V78，迁移顺序检查在它们合进去之前是红的 | 合并顺序由主会话排；V79（#338）、V80（#343）已合，V81 接在后面，迁移顺序检查通过 |
