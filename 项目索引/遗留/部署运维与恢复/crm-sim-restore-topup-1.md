<!-- 遗留（项目索引第 9 节）：crm-sim-restore-topup#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
### crm-sim-restore-topup#1 留下的（主流程通了以后再补，C166）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 服务器上的编排文件（compose）不会跟着版本自动更新：测试服的 compose.yml，以后生产机的 `deploy/compose.prod.yml` 复制件也一样 | **现状（代码走查，证实）**：`crm install` 把 `deploy/compose.yml`（测试）或 `deploy/compose.prod.yml`（生产，`--production`）复制成 `/opt/crm/compose.yml`，只复制这一次；`crm update`（每分钟）只拉新镜像、按本机这份 compose.yml 重建应用容器，不下载、不比对编排文件。工具本身有"！！！工具版本旧"提示（镜像标签 `app.crm.deploy-tool.sha256` 和本机工具比），**编排文件没有这样的比对**。测试服已经出过一次：12-25 装的 compose.yml 没有 #220（12-29）加的 crm-mt5-sim 卷，落盘从来没生效。`deploy/compose.prod.yml` 12-23 一天里改了 5 次（#163、#166 及复审：备份账号、恢复账号、镜像变量）；还没有生产机，所以现在没有差异（推断）。**风险**：以后改了 `deploy/compose.prod.yml`（新环境变量、新卷、新服务、数据库账号授权、资源上限、镜像 digest），生产机还按装机时那份跑：轻的是新功能缺配置启动失败或静默不生效，重的是安全收紧（例如账号权限收窄）没到生产却以为到了。**建议放进上线清单**：每次 `deploy/compose.prod.yml` 有改动的版本上生产前，Amos 按"更新工具"一节同样的方式下载、核对校验值、替换 `/opt/crm/compose.yml`；可以考虑像工具一样把编排文件的 sha256 写进镜像标签，让 `crm update` 比对后醒目提示（只提示、不自动替换） |
| 2 | `crm demo-seed` 灌之前只查 MT5 账号和成交号，不查 TopUP 客户登记 | 模拟器清空后直接 `demo-seed --resume`：已有客户取地址时 crm 库里有、不再找 TopUP，灌数里的入金一步会被模拟器拒（"还没取过地址"），停在半路；现在运维手册写的是先 `sim-restore --confirm`。要不要让 demo-seed 灌前也查、不齐就提示先 sim-restore，待定 |
| 3 | `sim-restore` 补登记只补地址，不补以前的到账、打款、回调记录 | 和 MT5 只补账号一样：以前的到账记录（事件号）补不回来，`topup-sim replay` 只能重放补登记以后新发的到账 |

### crm-sim-restore-topup-review#1（审查 #259，🔴0、🟡5）
| # | 事项 | 说明 |
|---|---|---|
| 1 | ~~运维手册说测试服 compose.yml 没有卷~~ | **crm-sim-restore-topup#2 已改**：测试服 12-30 18:16（北京时间）已换成带卷的版本（cfca149f），手册、项目地图按现状写 |
| 2 | ~~TopUP 模拟器没启动时 MT5 账号也补不了~~ | **#2 已改**：TopUP 这块问不通只影响 TopUP，MT5 照补，最后退出 1 |
| 3 | ~~整段数据当 python 参数，超过 128KB 就失败~~ | **#2 已改**：都改成走标准输入（含备份的表行数两处），加机器检查；同类第 2 次记进问题索引《部署运维与恢复》 |
| 4 | ~~e2e 没验证禁用客户真能入金~~ | **#2 已补**：禁用状态下 `topup-sim deposit` 12，入金单在这位客户名下、不发站内信 |
| 5 | ~~e2e 直接改库禁用客户~~ | **#2 已改**：用后台接口 `POST /api/admin/customers/{id}/disable`、`/enable`（演示管理员登录后台），记审计 |
