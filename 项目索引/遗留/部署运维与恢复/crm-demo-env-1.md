<!-- 遗留（项目索引第 9 节）：crm-demo-env#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-demo-env#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】~~mt5-sim 重启后模拟器数据清空~~ | **#220（crm-demo-env#5）已改**：状态落盘到命名卷 `crm-mt5-sim`，重启、换版本都还在；已经丢的用 `crm sim-restore` 按 crm 镜像补账号和余额。还剩：补回来的账号没有以前的成交、持仓，MT5 密码要客户重设；状态文件损坏只能挪走后从空开始再补账号 |
| 2 | 【D 未修】~~演示数据只能灌一次~~ | **#215（crm-demo-env#3）已改**：中断了用 `crm demo-seed --resume` 接着灌；要从头来仍是重建整套，没有"清掉演示数据"命令 |
| 3 | 【D 未修】后台 IP 白名单开着时灌数被挡 | 灌数程序在 Docker 内网登录后台，来源不是 Amos 的 IP；现在只在说明里写"灌之前别开白名单"，可以考虑灌数期间临时放行内网地址 |
| 4 | 【D 未修】返佣要等返佣任务下一轮才出现 | 服务器上每 5 分钟一轮，灌完立刻看后台 IB 页可能还没有；`crm demo-seed` 只打印提示，不等；（#217）`crm demo-trade` 同样只打印"几分钟后出佣金明细"，不等 |
| 5 | 【D 未修】`e2e/demo/demo-seed.spec.ts` 本机没跑过 | 本机没有 Playwright 浏览器，只在 CI 的 `e2e-demo` job 跑；灌数本身在本机整套上真跑过 |
| 6 | 【D 未修】#214 审查 🟡B：测试环境填了真的 `CRM_TOPUP_URL`、没填 `CRM_TOPUP_KEY` 时回落到模拟器的 Key | `deploy/compose.yml` 里 `CRM_TOPUP_KEY: ${CRM_TOPUP_KEY:-${CRM_TOPUP_SIM_KEY:-}}`；真 TopUP 会 401，不会泄露真密钥，但报错不直观；可改成 URL 不是模拟器时不回落 |
| 7 | 【D 未修】#214 审查 🟡D：`crm topup-sim`、`crm sim-mails` 不记执行人 | 只在测试环境、只读或只动模拟器；要不要像 demo-seed 一样要 `--operator` 并记审计待定 |
| 8 | 【C 未修】门户和后台没有历史成交、持仓明细页，待产品定。**Amos 01-01 定：这一批不做，排期**（原 B 档）。（#217）门户、后台没有"历史成交 / 持仓明细"页 | 验收 A8 要"看得到历史成交"：门户账户卡片只有持仓数、净值，成交号只在佣金明细里；`crm demo-trade` 把成交号、持仓号打在屏幕上。要不要做成交 / 持仓页待产品定 |
| 9 | 【B 已修】门户账户卡片余额要等账号同步，成交后不立即更新。**核对（crm-batch-b#1）**：crm-regression-fix-b#1 第 6 项已改成余额和净值同一次从 MT5 实时取（`PortalAccountsController`，MT5 没给 / 取不到 / 账号不是 ACTIVE 才退回快照），门户首页和交易账号页都走 `/api/portal/accounts`；用例 `PortalAccountsLiveBalanceTest`（已修：#266）。（#217）门户账户卡片的余额列要等账号同步 | `mt_account.balance` 只在账号同步（每 15 分钟、crm-app 启动 1 分钟后第一轮；crm-sync-stale#1（#277）以前是启动 1 小时后）或后台"立即同步"时更新，造完成交净值马上变、余额列晚；要不要成交后触发同步待定 |
| 10 | 【D 未修】（#217）`crm demo-trade` 用迁移账号只读查库 | 宿主机脚本直接 `crm_mysql` 跑 `SELECT`（客户号 / 登录号已按正则核过）；没走 crm-app 的接口（不加 crm-app 代码）。要不要改成 `/internal/ops/` 接口待定 |
