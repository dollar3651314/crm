-- 第 4 批 B4-1：出金主路径（说明书 05、流程 ⑤/⑯、技术方案 5.5）。
-- 审批类型：出金审批（单人，SP-05，24 小时）。
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('WITHDRAW', '出金审批', 'Withdrawal approval', 'SP-05', 1440, 0, 1);

-- 出金客户邮件（W⑤-1：邮件 + 站内信；文案见《出金邮件文案-v1》，一字不改）。V6 之后只插新键，中英各一行。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_WITHDRAW_SUBMITTED', 'zh', 1, '【crm】出金申请已提交：{amount} USD', '你的出金申请已提交，金额 {amount} USD，已从钱包冻结。审核结果会邮件通知你，可在门户"出金"页查看进度。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_SUBMITTED', 'en', 1, 'Withdrawal request submitted: {amount} USD', 'Your withdrawal request for {amount} USD has been submitted and the amount is on hold in your wallet. We will email you the result; you can follow it on the Withdraw page of the portal.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_REJECTED', 'zh', 1, '【crm】出金未通过：{amount} USD 已退回钱包', '你的出金申请（{amount} USD）未通过，原因：{reason}。金额已全部退回钱包。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_REJECTED', 'en', 1, 'Withdrawal rejected — {amount} USD refunded to wallet', 'Your withdrawal request for {amount} USD was not approved. Reason: {reason}. The full amount has been returned to your wallet.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_COMPLETED', 'zh', 1, '【crm】出金完成：{amount} USD', '你的出金已完成，{amount} USD 已付到 {chain} 地址 {addressMasked}。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_COMPLETED', 'en', 1, 'Withdrawal completed: {amount} USD', 'Your withdrawal is complete. {amount} USD has been paid to your {chain} address {addressMasked}.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));

-- 付款地址写一次不改：服务层只写一次，之后所有 UPDATE 都不带 to_address（不建触发器：迁移检查只允许只增表加触发器）。

-- 出金回调 / 每 5 分钟查询按付款编号找单。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_payout (payout_no);
