<!-- 遗留（项目索引第 9 节）：crm-async-dispatch#3 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-async-dispatch#3 留下的（主流程通了以后再补，C166）
| 来源 | 内容 | 现在 |
|---|---|---|
| #276 复审 🟡1（crm-async-dispatch#3） | 【C 未修】后台英文界面缺 `err` 英文键的存量错误码 283 个（`arch/AdminErrorKeysTest.MISSING`，只减不增），英文界面显示后端中文 | 记录；按模块逐批补英文、补一个删一行 |
| #276 复审 🟡1（crm-async-dispatch#3） | 【D 未修】错误码放在变量里再抛的 12 处（`UNRESOLVED_MAX`，只许变小：审批原因必填 / 太长、重置 2FA、IP 白名单、KYC、审批中心、调线、会话失效），检查看不见具体是哪个码 | 记录；改成常量后把上限调小。（#286）crm-async-dispatch#4 追辅助方法后降到 4 处（见 `项目索引/遗留/资金/crm-async-dispatch-4.md`） |
| crm-async-dispatch#3 代码走查 | 【B 已修】资金单状态变化的英文提示说成了员工被改过。顶层 `err.STATE_CHANGED` 的英文写的是"员工刚被别人改过"，资金单状态变化（`FundTxServiceImpl` 409）也用这个码，英文界面说成员工 | B（主会话 12-31 定）；线索，未在界面复现：资金这边改用自己的码或页面自己的翻译（已修：#PRNUM crm-batch-b#1，后台 `errorText` 加页面范围 scope，资金页（资金管理、全部流水、客户划转、对账差异、恢复孤儿卡）传 `funds`，先取 `funds.err.STATE_CHANGED`"这张资金单的状态刚变了"，没有再落回全局） |
| crm-async-dispatch#3 代码走查 | 【B 已修】出金详情“不能退回”的原因英文界面显示中文。出金详情"不能退回"的原因 `refundBlockedReason` 是后端中文，英文界面照显示中文 | B（主会话 12-31 定）：原因改成码 + 两边翻译（已修：#PRNUM 出金详情另给 `refundBlockedCode` + `refundBlockedDiff`，退回和恢复核对的 409 `WITHDRAW_REFUND_BLOCKED` 带 `reason` 码 + `diff`，后台按码取 `funds.refundBlocked.<码>` / `err.WITHDRAW_REFUND_BLOCKED_<码>` 两边翻译；没有码的旧回应照显示原话） |
| #276 复审 🟡3（crm-async-dispatch#3） | 【C 未修】超龄转人工和补发扫描一样只在选单时排除挂起中的单，条件更新里不再查挂起表：挂起恰好插在选单和更新之间的这一张照转状态不明（往人工核对方向错，不会多付） | 记录 |
| #276 复审 🟡1（crm-async-dispatch#3） | 【D 未修】机器检查只要求后台顶层 `err` 有键：门户专用控制器（`Portal` 开头）不算；服务层两边共用的码门户专用的也要求后台有英文（多要不少要） | 记录 |
| crm-async-dispatch#3#2 代码走查 | 【C 未修】后台 KYC 认证单不在范围 / 不存在回 404 `KYC_NOT_FOUND`（中文"没有这张认证单"），顶层 `err.KYC_NOT_FOUND` 的英文是"这位客户还没提交认证"，意思对不上 | 记录（线索，未在界面复现） |
