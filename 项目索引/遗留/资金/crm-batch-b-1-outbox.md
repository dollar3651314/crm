<!-- 遗留（项目索引第 9 节）：资金 1 / 通知 1 第一步（出金三处客户通知改成和业务同一事务）留下的。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### 资金 1 / 通知 1 第一步留下的（crm-batch-b1-outbox）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】TopUP 回调那条路（`WithdrawalPayoutService` 回调里的 `notifyDone` / `notifyRefunded`）和审批驳回的 `notifyRejected`（#341 审查 crm-review#68 🟢3）还在事务里吞错 | 站内信、发件箱本来就在回调事务里写，但出错只记日志。要是错误让 MySQL 把整个事务回滚了（死锁、锁等待超时），吞掉后调用方接着提交的是一个空事务：单子没改、钱包没动，接口却当成功。这次只改了派工点名的三处（改成 `writeDone` / `writeRefunded`，出错往外抛、整个回滚）；回调、审批驳回（`rejected` → `notifyRejected`，审批中心驳回事务里）放进第二步一起改 |
| 2 | 【C 未修】第二步：其余"提交后另开事务写通知"的地方 | `TradeNotices`（改 MT5 密码）、`IbMoveNotices` / `IbApplyNotices` / `RebateNotices` / `CommissionWithdrawalNotices` 的 AFTER_COMMIT 监听、`SettlementService` 日结 E-28、`KycService`；`AdjustmentReversalListener`、`RestoreOrphanService`、`ApprovalNoticeListener`、`EmailOwners` 逐个核算不算通知。等第一步合了单独一个 PR |
| 3 | 【D 未修】"提交出金"没有"外层事务回滚 → 没有通知"的用例 | 提交出金不能包进外层事务（`wallets.ensureBoth` 只许在事务外调）；它的"回滚就都没有"由"站内信写失败 → 整个提交回滚、没有出金单、没有邮件"证明（`WithdrawalNoticeInTxDbTest.submitNoticeFailsRollsBack`） |
| 4 | 【D 未修】站内信或邮件写失败，现在会让提交出金、财务退回、恢复核对整个失败（以前只记日志、业务照样成功） | 按派工"和业务同一事务"做，和审批站内信的做法一致（`NoticeWriteFailsTest`：站内信写失败整个审批回滚）。模板缺失启动检查会拦（`TemplateStartupCheck`），平时只有库出错才会碰到。要改回"失败只记日志"得另定 |
