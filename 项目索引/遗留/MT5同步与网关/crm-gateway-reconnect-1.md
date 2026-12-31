<!-- 遗留（项目索引第 9 节）：crm-gateway-reconnect#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-gateway-reconnect#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【A 已修】~~**资金命令可能被 JDK 自己重发一次**：JDK HttpClient 对 GET / HEAD 在一个字节都没收到就断开时会悄悄重发一次，`trade/balance`、`user/add`、`user/update` 都是 GET~~ | **crm-gateway-fund-replay#1 已修**：`NoAutoResend`（`retrylimit=1` + 构造时自检），`Outcomes.WRITE` 网关自己也不重试；`GatewayFundReplayTest` 守住 |
| 4 | 【A 已修】~~万一 MT5 真的执行了两次（同一 CRM#单号两笔同额），crm 实时发现不了：`TransferService.resolveUnknown`、`TransferReconService` 找到第一笔金额对上的就 `break` 记完成，不看有没有第二笔（代码走查）~~ | **已修（#239，crm-fund-dup-detect#1）**：四条实时路径共用 `SameNoDeals` 数全部余额成交，多于 1 笔不记完成、转待人工 + `FUND_ALERT` 高级提醒（日对账解冻前的实时查继续冻结）；日对账按单号跨日合计，说明写每笔成交号和跨日合计（`SameNoDealsDbTest`、`ReconMt5Test.sameOrderTwice`）。**更正**：原来写的"两笔跨了日界推断对不出来"不对——#114 审查 🔴2 起日对账已会查成交副本里别的日子的同单号成交，同一天两笔、跨日两笔都能对出来（`sameOrderTwice` 一直覆盖）；这次补的是"这一天只看到 1 笔"时说明里的成交号和"crm 没完成"那一类的说明 |
| 2 | 【D 未修】本机复现 DNS 负缓存要先让网关的 DNS 正缓存过期（> 30 秒没新建连接），CI 上 #230 那次是 32.9 秒停机中的那次调用碰巧新建连接 | 没写成自动化测试（要 Docker 内置 DNS）；`GatewayReconnectTest.dnsCacheShortened` 只核对设置值 |
| 3 | 【C 不改】读超时不作废会话：MT5 进程卡死（连接在、不回话）时每次调用都要等满读超时，直到 60 秒探活 `markLost` | 和"MT5 只是慢"分不开，这次按派工"业务性的拒绝 / 慢不当连接失败"不改 |
