<!-- 遗留（项目索引第 9 节）：crm-e2e-sendcode#2（#309）留下的。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-e2e-sendcode#2 留下的
| 来源 | 内容 | 现在 |
|---|---|---|
| #309 审查 🟡1（主会话 12-31 定进清单，这次不开下一轮） | 【D 未修】`scripts/check-e2e-sendcode.mjs` 收紧后误拦几种正常写法：① 断言文字写成正则（`toContainText(/正在发往/)`）；② 文字放在函数里的局部 `const`（只认同文件顶层 const）；③ 先把提示框存进变量（`const tip = page.getByTestId('code-sent'); await expect(tip).toContainText(…)`）；④ 选项里带 `message`。拦下时提示里给了正确写法，不会卡死 CI | 待排期 |
