-- 第 7 批 B7-2 每个动钱出口先看闸门（说明书 R-43-01、R-43-02、R-06-03；技术方案 8.7 续第 3、4 条）。
-- 迁移号是占位：任务书预排 V56，已被 #146（B7-7）用掉；合并时按 staging 当时最大号 + 1 改名（文件内容不变）。
--
-- 1. 资金单新状态（fund_tx.status 是 VARCHAR(24)、没有 CHECK 约束，只记在这里）：
--    PENDING_FIN_CONFIRM 出金·待财务确认（恢复时待付款 / 付款中 / 不明的出金，和恢复期间审批通过的出金；不发、不改、不解冻）；
--    APPROVED_WAITING   调账 / 提佣·已通过·等执行（恢复期间审批通过，钱没动；确认后 B7-4 按审批通过时间执行）。
-- 2. 划转开关（Q5 默认 A）：'1' 开 / '0' 关；只在提交时查（划转、互转），已提交的照常走完。`crm restore` 写 '0'（B7-1）。
INSERT IGNORE INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES
  ('TRANSFER_ENABLED', '1', UTC_TIMESTAMP(3), NULL);
