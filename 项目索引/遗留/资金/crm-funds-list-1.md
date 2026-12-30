<!-- 遗留（项目索引第 9 节）：crm-funds-list#1 后台留下的（#218 审查 crm-funds-list-review#1 🟡，主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-funds-list#1 后台留下的（#218 审查 crm-funds-list-review#1 🟡，主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 时区没标注 | 日期筛选按服务器日算，列表和详情显示 UTC，页面都没写；产品口径按原型"时间是服务器时间"统一 |
| 2 | MT5 登录号不看 KH-15 | 默认和客户档案划转一致：没有 KH-15 不返回 `login` / `toLogin` / 子单 `login` |
| 3 | "按类型"金额含全部状态 | 旁边要注明，或只算已完成 |
| 4 | 入金 tab 统计卡比原型少 | 原型还有待财务笔数、差额合计等 |
| 5 | "恢复核对"tab 总是显示 | 应按权限 / 有没有待核对隐藏 |
| 6 | 统计 SQL 可能扫大范围 | 等压测数字（L2-ledger、L2-deposits 已进压测清单） |
| 7 | 打码函数放的位置（#218 复审 🟡） | `funds.ledger` 直接依赖 `funds.withdraw.WithdrawalPayoutService.addressFor`（实现类）；该挪到公共处（如 `funds.api` 的地址打码） |
