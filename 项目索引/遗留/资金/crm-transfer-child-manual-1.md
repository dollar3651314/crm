<!-- 遗留（项目索引第 9 节）：crm-transfer-child-manual#1 留下的（主流程通了以后再补，C166）（#242）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-transfer-child-manual#1 留下的（主流程通了以后再补，C166）（#242）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【B 已修】超管手动完成划转单时没标“单人完成”、不发高级提醒。钱包 ↔ MT5 划转单的标完成 / 标失败，超管做的没标"管理员单人完成"、不发高级提醒 | 已修：crm-batch-b#2（#PR号）`TransferService.markDone / markFailed` 照互转子单加：超管做的审计标"管理员单人完成"、发一条高级提醒（放在所有加锁读之后） |
| 2 | 【C 未修】恢复后的启动转换（`FundsRestoreConversion` 的划转标记）不认"第二段标失败、钱还冻着"这一档 | 恢复点之后财务标失败的第二段，恢复回来是标失败之前的状态（待人工），按原有转换处理；恢复点之前已标失败的照日对账走。要专门处理再补用例 |
| 3 | 【B 已修】门户资金记录页的互转行没有“正在核对”说明。门户资金记录页（`RecordsPage`）的互转行没有"正在核对"说明 | 已修：crm-batch-b#2（#PR号）`FundRecordsService` 给互转父单带同一个 `checking`，门户资金记录页说明栏带"正在核对"那一句 |
| 4 | 【C 未修】第二段标失败到日对账之间（最长到次日 00:30 后），财务不能再改主意（子单已失败，再标 409 `NOT_MANUAL`） | 按需求 R-06-07 以日对账为准；要能撤回得另加入口 |
| 5 | 【D 已修】#239（fund-dup-detect）的 `SameNoDealsDbTest` 手工 new `AccountTransferService`、`TransferReconService`：本 PR 给两者构造器各加了参数，后合的一个要跟着改 | 合并顺序由主会话定；（#242）crm-transfer-child-manual#2 已改：#239 先合，本 PR 合 staging 时跟着改了两处构造 |
| 6 | 【D 未修】人工处理（标完成 / 标失败）和"不明再查"`resolveRound` 同时碰同一张子单，没有专门的并发用例 | 两边都先锁客户行再锁资金单、锁后重看状态（代码走查），没写用例；要补就照 `TransferChildManualDbTest` 的并发用例加一条 |
| 7 | 【C 未修】日对账同一天重跑（夜间链重跑第 ③ 步）时，标失败单查到同单号多笔会再发一封高级提醒 | `TransferService.alertDuplicateKept` 不去重（单子还是"已失败"，没有地方记"已提醒"）；要去重得加列或查发件箱 |
| 8 | 【D 未修】`TransferChildManualPermTest` 本机跑出过一次 staff 表留 7 行（`LeftoverRowsGuard`），复跑没有复现 | 未查到原因；CI 上没出现过，再出现时先看是哪个用例建的员工没删 |
