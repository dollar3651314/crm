<!-- 遗留（项目索引第 9 节）：crm-final-acceptance#1（测试经理整体验收）留下的测试设施缺口（crm-leftover-accept#1 登记）。一个派工一个文件 -->
<!-- split-index：这一行以下是原文 -->
### crm-final-acceptance#1 留下的
| # | 事项 | 说明 |
|---|---|---|
| 1 | 【D 未修】测试环境缺工具，模拟器不能补发一笔迟到的入金回调，迟到超过 60 秒的业绩归属只能靠 `TopUpCallbackDbTest` 守 | 测试经理在测试服上造不出"回调迟到 60 秒以上"的入金，没法手工验业绩记给谁；要补就给 TopUP 模拟器（`crm topup-sim`）加"按事件号补发一次回调"的命令 |
