<!-- 遗留（项目索引第 9 节）：资金 1 / 通知 1 第一步（出金三处客户通知改成和业务同一事务）留下的。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### 资金 1 / 通知 1 第一步留下的（crm-batch-b1-outbox）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 已修】TopUP 回调那条路（`WithdrawalPayoutService` 回调里的 `notifyDone` / `notifyRefunded`）和审批驳回的 `notifyRejected`（#341 审查 crm-review#68 🟢3）还在事务里吞错 | 站内信、发件箱本来就在回调事务里写，但出错只记日志。要是错误让 MySQL 把整个事务回滚了（死锁、锁等待超时），吞掉后调用方接着提交的是一个空事务：单子没改、钱包没动，接口却当成功。这次只改了派工点名的三处（改成 `writeDone` / `writeRefunded`，出错往外抛、整个回滚）；回调、审批驳回（`rejected` → `notifyRejected`，审批中心驳回事务里）放进第二步一起改。**第二步已做**：回调完成 / 拒绝直接调 `writeDone` / `writeRefunded`，`notifyRejected` 不再吞错；写失败整个回滚，同一笔回调再来一次站内信、发件箱各 1 条（`WithdrawalNoticeInTxDbTest` 第二步 6 条） |
| 2 | 【C 已修】第二步：其余"提交后另开事务写通知"的地方 | `TradeNotices`（改 MT5 密码）、`IbMoveNotices` / `IbApplyNotices` / `RebateNotices` / `CommissionWithdrawalNotices` 的 AFTER_COMMIT 监听、`SettlementService` 日结 E-28、`KycService`；`AdjustmentReversalListener`、`RestoreOrphanService`、`ApprovalNoticeListener`、`EmailOwners` 逐个核算不算通知。等第一步合了单独一个 PR。**第二步已做**：`IbApplyNotices` 客户 E-22（申请人、所选上级）改在审批通过事务里写（`approvedInTx`，员工那几封照旧提交后）；`CommissionWithdrawalNotices` 改成同步监听、在发事件的业务事务里写；`SettlementService` E-28 改在每个 IB 的日结事务里写；`TradeNotices`、`KycService` 核过本来就在事务里写；其余 4 个不是客户通知（见 PR 正文）；`IbMoveNotices` E-27、`RebateNotices` E-25 和 KYC 给上级的信要加锁，见第 5～7 条（`NoticeInTxRebateDbTest`） |
| 3 | 【D 未修】"提交出金"没有"外层事务回滚 → 没有通知"的用例 | 提交出金不能包进外层事务（`wallets.ensureBoth` 只许在事务外调）；它的"回滚就都没有"由"站内信写失败 → 整个提交回滚、没有出金单、没有邮件"证明（`WithdrawalNoticeInTxDbTest.submitNoticeFailsRollsBack`） |
| 4 | 【D 未修】站内信或邮件写失败，现在会让提交出金、财务退回、恢复核对整个失败（以前只记日志、业务照样成功） | 按派工"和业务同一事务"做，和审批站内信的做法一致（`NoticeWriteFailsTest`：站内信写失败整个审批回滚）。模板缺失启动检查会拦（`TemplateStartupCheck`），平时只有库出错才会碰到。要改回"失败只记日志"得另定 |
| 5 | 【C 未修】`IbMoveNotices` E-27（调线）还是提交后另开事务写 | 要加锁才能改，主会话 01-01 定单独排期。调线事务没锁收件的各位 IB 客户行，`Customers.addNotice` 要求本事务已锁收件人，搬进事务得先按锁顺序加锁 |
| 6 | 【C 未修】`RebateNotices` E-25（返佣汇总）还是提交后另开事务写 | 要加锁才能改，主会话 01-01 定单独排期。同上：发信的事务没锁收件客户行 |
| 7 | 【C 未修】KYC 通过时给上级 IB 的站内信是直接 INSERT、没锁上级客户行 | 要加锁才能改，主会话 01-01 定单独排期。在 KYC 事务里、和业务同提交，但绕过了 `Customers.addNotice` 的"本事务已锁收件人"核对 |
| 8 | 【D 未修】改 MT5 密码：网关已经改好密码后，站内信写失败接口回 500，客户以为没改成 | 主会话 01-01 定这次不改。`TradeNotices` 改密码没有数据库业务事务，站内信是改完后单独写的 |
| 9 | 【D 未修】出金查询一轮（`queryRound`）没有逐单 try/catch，一张单出错整轮停下 | 以前就这样（第二步核回调幂等时看到）；这次站内信写失败也会让这张单抛出、后面的单等下一轮 |
| 10 | 【D 未修】提佣"恢复确认后执行"（`CommissionWithdrawalService.executeWaiting`）的到账 E-29 没有单独的"写失败整个回滚"用例 | 和审批通过同一个同步监听、同一个事务（开头锁了客户行），第二步只做了代码走查；要补用例得造恢复等执行的提佣单（`RestoreGateCommissionDbTest` 的造法） |
