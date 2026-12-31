<!-- 遗留（项目索引第 9 节）：crm-regression-fix-a#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-regression-fix-a#1 留下的（主流程通了以后再补，C166）
| 来源 | 内容 | 现在 |
|---|---|---|
| crm-regression-fix-a#1 PR1 | 【C 未修】单笔金额有上限，累计没有：余额 + 多笔加钱调账理论上仍可能超过 DECIMAL(18,2)（要上万笔上限值的调账，推断实际碰不到） | 记录；要做时在钱包写入口按\"写后余额\"再查一次 |
| crm-regression-fix-a#1 PR1 | 【C 未修】调账单号在别的写库失败（不是金额）时照样跳号：单号用 `REQUIRES_NEW` 事务外先取（项目地图第 33 条，不在事务里借第二个连接），设计如此 | 待产品定：单号要不要求连续 |
| crm-regression-fix-a#1 PR1 | 【C 未修】孤儿付款导入（`RestoreOrphanService`）的金额没有上限（运维导入的文件，只查 >0 和 64 个字符以内）；这次扫同类没改 | 记录 |
| crm-regression-fix-a#1 PR1 | 【C 未修】发码被\"每小时\"限次拦时 `retryAfter` 可能是几千秒，按钮显示\"3412 秒后可重发\"，不好读 | 待定：超过 60 秒改成按分钟显示 |
| crm-regression-fix-a#1 PR1 | 【C 未修】出金被业务规则拒不再用掉验证码，但照样算\"每分钟最多提交 3 次\"：连填错 3 次第 4 次会 429（以前填错一次就得重新发码） | 记录；要不要把被业务规则拒的从计数里拿掉，待产品定 |
| crm-regression-fix-a#1 PR1 | 【D 未修】建单事务回滚时码也回滚（码在事务里用掉），没有用例造出\"检查都过了、事务里冻结失败\"的场景来证明（代码走查） | 记录 |
| crm-regression-fix-a#1 PR1 | 【B 未修】后台出金详情页（`FundsPage` 的 `withdraw-detail`）还是把接口回应整段 JSON 显示，风险标记 riskFlags 没有正式展示 | 待排期 |
| crm-regression-fix-a#1 PR1 | 【C 未修】后台英文界面：`AMOUNT_INVALID`（不带 TOO_LARGE）仍显示后端中文原文（这次只给 TOO_LARGE 加了中英文案） | 记录 |
| crm-regression-fix-a#1 PR1 | 【C 未修】已认证客户 KYC 再提交被拦；以后做\"改姓名重新认证\"（AC-02-58）要放开这一条 | 记录 |
