# 遗留：crm-fixes-c#1（#275，主按钮悬停色对比度、对比度检查量悬停态、TopUP 回调用例按住时钟）

主流程已通（主按钮悬停白字 5.92:1，CI 稳定），下面这些是 #275 审查的 🟡，只记不改（crm-sync-stale#2 派工），进《待统一修复清单》排期。

| # | 内容 | 建议 |
|---|---|---|
| 1 | 【D 未修】#275 审查 🟡1：悬停态只量了主按钮（`.ant-btn-primary`），默认按钮、链接、菜单、标签页的悬停，以及 `:active`、`:focus-visible` 都没量 | `e2e/support/contrast.ts` 的 `HOVER_SELECTORS` 逐类加，强制伪类同一套 CDP 写法（`:active`、`:focus-visible` 也能用 `CSS.forcePseudoState`）；先量一遍看有多少处不够再定改主题还是改检查 |
| 2 | 【D 未修】#275 审查 🟡3：`crm-app/src/test/java/app/crm/testsupport/PinnableClock.java` 只适合在单线程、同步调用的一段里按住（按住期间别的线程、后台任务拿到的也是按住的时刻），类注释里还没写明 | 在类注释写明"只在用例线程里同步调用的一段 `pinNow()` … `release()` 之间用；异步、多线程场景用 `MutableClock`" |
| 3 | 【D 未修】#280 审查 🟢1：`e2e/tests/admin-list-stats.spec.ts` 第 139 行注释还写着"#328b7e / #308a7d 白字 4.1:1，全站主按钮的悬停色，不是本 PR 改的，记遗留"，#275 已经把悬停色改成 #187065，这句过时了 | 改成"悬停色已改成 #187065（#275），量之前移开鼠标是为了不量到过渡中的颜色" |
