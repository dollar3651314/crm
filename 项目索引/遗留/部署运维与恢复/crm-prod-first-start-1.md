<!-- 遗留（项目索引第 9 节）：crm-prod-first-start#1 留下的（主流程通了以后再补，C166）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-prod-first-start#1 留下的（主流程通了以后再补，C166）
| 来源 | 内容 | 现在 |
|---|---|---|
| crm-prod-first-start#1 ④ | 【C 未修】crm-app 自己没有连库重试（没配 Flyway `connect-retries`、数据源重试），库一时连不上就退出、靠 restart 拉起。`crm update` 已先等库健康（①），这是第二道保险：rollback / restore 起 crm-app、服务器重启后 docker 同时拉起 mysql 和 crm-app 时也不会退出一次 | 未做 |
| crm-prod-first-start#1 | 【C 未修】服务器重启后 docker 按 restart 策略同时拉起 mysql 和 crm-app，crm-app 可能先退出一次；若这时正好碰上定时器的 `crm update`，库已健康（①过了）但换应用那次 `--wait` 仍可能看到 unhealthy、误报一次（推断，未验证；④ 做了就不会） | 未做 |
| #246 审查 🟡3（crm-prod-first-start-review#1） | 【C 未修】`crm rollback` 回滚后等健康没过的告警（`deploy/crm` 回滚那段 `alert "回滚后 … 秒内健康检查没通过"`）还是旧写法：写上限不写实际秒数、不分等满 / 中途，也不带 `cause` | 未做 |
| #246 审查 🟡4（crm-prod-first-start-review#1） | 【C 未修】`wait_fail` 只按"实际秒数是否到上限"分等满 / 中途：compose 因为别的原因失败（拉不到镜像、端口冲突、compose 文件错）也会很快返回，被说成"有容器中途变 unhealthy 或退出"，原因说偏；要分清得看 compose 的输出或容器状态 | 未做 |
| #246 复审 🟡1（crm-prod-first-start-review#2） | 【C 未修】`DeployOpsController` 收到不认识的 `cause` 时静默沿用旧标题，后端不打日志也不计数：工具和 crm-app 版本对不上时没人知道；建议打一行 warn（带 cause 值） | 未做 |
| #246 复审 🟡2（crm-prod-first-start-review#2） | 【C 未修】app-timeout / app-exited 的标题写"应用容器"，实际等的是 compose 里换的几个服务（生产 mt-gateway、crm-app、web，测试环境再加 mt5-sim），范围笼统；正文里有服务名，标题要不要列出来再定 | 未做 |
