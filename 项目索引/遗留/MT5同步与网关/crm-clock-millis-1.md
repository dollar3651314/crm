<!-- 遗留（项目索引第 9 节）：crm-clock-millis#1 审查留下的（crm-clock-millis-review#1，🔴0 🟡4；#245）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-clock-millis#1 审查留下的（crm-clock-millis-review#1，🔴0 🟡4；#245）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】`CustomerRepo` 第 234、240 行直接写 `LocalDateTime.ofInstant(clock.instant(), UTC)`，没走 `ClockConfig.utc()` | 注入时钟已按毫秒走，现在无害；建议统一改用 `utc()`，并加 arch 检查禁止这种写法 |
| 2 | 【D 未修】`ClockMillisTest` 没禁止 main 代码直接用 `Instant.now()`、`LocalDateTime.now()`、`System.currentTimeMillis()`（目前 3 处，都无害） | 建议禁掉、配白名单（白名单只减不增，登记进 `check-shrink-only.mjs`） |
| 3 | 【D 未修】`MtSyncDbTest` 为钉时钟加了 `@Primary` 的 `PinnableClock`，多了一份 Spring 上下文，全量会慢一点 | 要省就把钉时钟改成不换 bean 的做法（例如共用 `TestClockConfig` 的上下文） |
