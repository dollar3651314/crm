<!-- 遗留（项目索引第 9 节）：crm-sysparam-fix#1 留下的（测试经理回归 R4，#225 系统参数）。一个派工一个文件 -->
### crm-sysparam-fix#1 留下的（系统参数防覆盖、国家清单可空、无姓名客户的摘要；#256）
- 【C 未修】`MailVars.put(name, null)` 会把 null 写成字符串 "null"（`String.valueOf`）：这次全仓扫过拼姓名的审批摘要、通知、列表，没再找到把客户姓名原样放进邮件变量的地方；但别的可空字段放进去也会显示 "null"。要彻底挡住，可以让 `put` 遇到 null 报错或换成空串，影响面大，没在这次改。
- 【C 已修】"客户 undefined"这次没在现有代码里找到（后台通知中心、IB 申请、对账、资金列表拼姓名的地方都用"姓名 || 客户号"或者先判空），推断是之前已经修掉的那一处；如果测试经理能给出页面，再补。
- 【D 未修】国家清单设成空只有集成测试（`SystemParamsTest.国家清单设成空`）和前端测试，e2e 没加这一步（e2e 栈的 .env 填了清单，清空会影响同一个栈里后面的注册用例）。
- 【C 未修】多实例：读参数的 1 秒缓存只在本实例（#225 审查 🟡2 原样）；防覆盖不受影响（保存时直接读库比版本号）。
- 【C 未修】`deploy/crm` 恢复数据时直接 `INSERT … ON DUPLICATE KEY UPDATE` 写几个开关（暂停入金、注册等），不加版本号；这些键不在系统参数页上，不影响防覆盖。以后系统参数页要管这些键时，恢复脚本也要 `version = version + 1`。
- 【D 未修】共用表检查 `SharedRowsGuard` 对 sys_param 不比 version 列（和 updated_at 一样只是"写过几次"）；param_value 照比。

### crm-sysparam-fix-review#1 审查留下的（🔴0 🟡6；#256）
- 【D 未修】🟡1 `SharedRowsGuard` 对 sys_param 的 version 可以收紧成"只许变大、不许变小"（现在是完全不比）；收紧时 `SystemParamsTest.restoreRows` 插回原行要带上 version，不然插回后版本号退回 1。
- 【C 未修】🟡2 用例或恢复数据把行插回去后版本号会退回去，理论上有 ABA：页面拿着旧版本号，恰好和退回后的版本号相同，保存会被放过。正常操作不会退回；要彻底防就插回时版本号取"原值和现值里大的那个 + 1"。
- 【D 已修】🟡3 已处理（crm-testrows-first#1，#257）：判断生产改成直接调 `ProductionGuard.isProduction(env)`，不再自己拼 profile 表达式。
- 【D 未修】🟡4 `CustomerNameUseTest` 按方法调用查，SQL 里直接取 `c.name` 拼文字（例如 SQL 的 CONCAT、或者查出来直接拼）看不到；目前全仓 SQL 里没有拼姓名的 CONCAT（本次搜过），以后要查可以加一条扫 SQL 字符串的检查。
- 【D 已修】🟡5 已处理（crm-testrows-first#1，#257）：`TestRows.mark` 在表还没建时按全 0 记。
- 【D 未修】🟡6 清空国家清单没有 e2e（同上面第 3 条）。

