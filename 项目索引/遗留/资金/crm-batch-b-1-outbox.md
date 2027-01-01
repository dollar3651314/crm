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
| 7 | 【C 未修】有两处站内信直接 INSERT `customer_notice`、绕过 `Customers.addNotice` 的"本事务已锁收件人"核对：KYC 通过时给上级 IB 的信（没锁上级客户行）；门户注册的 E-01 欢迎、E-02 给上级 IB"你有新客户注册"（`PortalAuthService.customerNotice`，在注册事务里、上级也锁了）（#347 审查 crm-review#78 🟢1 合成一条） | 要加锁才能改，主会话 01-01 定单独排期。都在业务事务里、和业务同提交；KYC 那处要先按锁顺序锁上级客户行，两处都改成走 `addNotice` 才有机器核对 |
| 8 | 【D 未修】改 MT5 密码：网关已经改好密码后，站内信写失败接口回 500，客户以为没改成 | 主会话 01-01 定这次不改。`TradeNotices` 改密码没有数据库业务事务，站内信是改完后单独写的 |
| 9 | 【D 已修】出金查询一轮（`queryRound`）没有逐单 try/catch，一张单出错整轮停下 | 以前就这样（第二步核回调幂等时看到）；这次站内信写失败也会让这张单抛出、后面的单等下一轮。**#347 审查 crm-review#78 🟡2 已修**：逐单 try/catch，一张出错记日志和一条高级提醒（`mt_alert`，种类 `WDR_QUERY_FAIL`，按单号去重），接着查下一张（`WithdrawalNoticeInTxDbTest.queryRoundOneFailsOthersGoOn`） |
| 10 | 【D 未修】提佣"恢复确认后执行"（`CommissionWithdrawalService.executeWaiting`）的到账 E-29 没有单独的"写失败整个回滚"用例 | 和审批通过同一个同步监听、同一个事务（开头锁了客户行），第二步只做了代码走查；要补用例得造恢复等执行的提佣单（`RestoreGateCommissionDbTest` 的造法） |
| 11 | 【D 未修】日结 E-28、提佣 E-29 / E-30 只注入了"站内信写失败"，没单独注入"发件箱（邮件）写失败"（#347 审查 crm-review#78 🟢3） | 站内信和邮件在同一个事务里先后写，发件箱写失败同样往外抛、整个回滚（代码走查）；出金那几条路有发件箱的用例 |
| 12 | 【D 未修】出金"5 分钟补查"和 TopUP 回调同时到同一张单，没有并发用例（#347 审查 crm-review#78 🟢4） | 两边都走 `applyPayoutInTx`：锁客户行 → 出金单后按状态判，后到的一方看到已完成 / 已退回就不推进、不再写通知（代码走查） |
| 13 | 【C 未修】#177（2026-12-23）之前建的、还开着、选了上级的 IB 申请单，要审核人先保存一次才能通过（#347 审查 crm-review#78 🟡1、crm-review#79，主会话 01-01 选 B'） | 要人工处理。实际能走的路：旧单照常能领取、驳回、撤回；领取后直接点通过回 409 `HANDLER_REJECTED`（why = `OLD_APPLY_RESAVE`，页面显示"请在 IB 申请页审核第 1 步点'保存'补上，再点通过"），什么都不写；领取人在 IB 申请页第 1 步点"保存"（上级不用改）后再通过就行。没做数据迁移（迁移检查只放行 Amos 同意的那一种 UPDATE）。现在没有生产机，旧单只在测试服 / 演示库里，测试服上有几张未查 |
