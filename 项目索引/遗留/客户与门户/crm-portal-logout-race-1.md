<!-- 遗留（项目索引第 9 节）：crm-portal-logout-race#1 审查留下的（crm-portal-logout-race-review#1，🔴0 🟡3；#243）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-portal-logout-race#1 审查留下的（crm-portal-logout-race-review#1，🔴0 🟡3；#243）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】e2e 竞态用例（`portal-auth.spec.ts`，route 固定"401 先到"）没做"去掉修复后变红"的实测 | 本机跑不了整套 e2e（要起 crm 全套容器，本机共用的 compose 不能动）；vitest 的同类用例做过变异、都红。要补就在 CI 上开一个去掉 `afterSignOut` 判断的临时分支跑一次 e2e，记下红的那条 |
| 2 | 【C 未修】"已退出登录"提示放在浏览器历史 state 里，在登录页刷新后还会显示 | 只影响提示文字；要改就在登录页显示后用 `navigate(".", { replace: true, state: null })` 清掉 |
