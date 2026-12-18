-- 第 4 批 B4-1：出金主路径（说明书 05、流程 ⑤/⑯、技术方案 5.5）。
-- 审批类型：出金审批（单人，SP-05，24 小时）。
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('WITHDRAW', '出金审批', 'Withdrawal approval', 'SP-05', 1440, 0, 1);

-- 付款地址写一次不改：服务层只写一次，之后所有 UPDATE 都不带 to_address（不建触发器：迁移检查只允许只增表加触发器）。

-- 出金回调 / 每 5 分钟查询按付款编号找单。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_payout (payout_no);
