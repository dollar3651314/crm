-- crm-proto-gap#1 第 2 项：E-11 入金到账给客户补发邮件（说明书 32 的 E-11"客户：邮件 + 站内信（写实付金额）"；以前只有站内信）。
-- V6 之后只插新键，中英各一行；金额 USD 两位小数（TZ-4）。客户邮件统一加固定结尾"这不是你本人的操作？请马上联系客服。"（TemplateKey），正文不再写。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_DEPOSIT_RECEIVED', 'zh', 1, '【crm】入金到账：{amount} USD', '你的入金 {amount} USD 已到账，已加到钱包，可以在门户"资金记录"里查看。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_DEPOSIT_RECEIVED', 'en', 1, 'Deposit received: {amount} USD', 'Your deposit of {amount} USD has been credited to your wallet. You can see it under Records in the portal.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
