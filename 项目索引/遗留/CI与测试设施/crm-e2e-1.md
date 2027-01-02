<!-- 遗留（项目索引第 9 节）：crm-e2e#1 留下的（#359 审查 crm-review#97 🟢3，以后写 e2e 点别的弹出层时先看）。一个派工一个文件；审查留下的写进被审那个任务的文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-e2e#1 留下的（#359 审查 crm-review#97 🟢3）
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【C 未修】antd DatePicker / Cascader / TreeSelect 等弹出层，以后写 e2e 点里面的选项前，先核有没有同类"拉回焦点"的 0 毫秒定时器 | Select 的是 rc-select `BaseSelect` `onInternalMouseDown`（crm-e2e#1 用 `chooseOption` 修掉、`check-e2e-text` 第四条规则管）；DatePicker 用 rc-picker、Cascader 用 rc-cascader（底下是 rc-select），TreeSelect 用 rc-tree-select，都没核过。现在 e2e 里没有点这些弹出层选项的用例，按 C166 等第一次写的时候核：有同类定时器就让 `chooseOption` 管到，规则四把对应的取选项函数加进去 |
