-- crm-a-batch#1#12：财务手工"付款状态不明退回钱包"（ZJ-05，WithdrawalPayoutService.refund）以前只发站内信、不发邮件；补客户邮件。
-- V6 之后只插新键，中英各一行；标题沿用出金"未通过"那一套（CUST_WITHDRAW_REJECTED）的口径，金额单位 USDT（V70 以后的种子不许写单独的 USD，CurrencyUnitTest）。
-- 资金记录里不另加一行（Amos 定）。客户邮件统一加固定结尾"这不是你本人的操作？请马上联系客服。"（TemplateKey），正文不再写。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_WITHDRAW_REFUNDED', 'zh', 1, '【crm】出金未通过：{amount} USDT 已退回钱包', '你的出金申请（{amount} USDT）未通过，原因：{reason}。金额已全部退回钱包。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_WITHDRAW_REFUNDED', 'en', 1, 'Withdrawal rejected — {amount} USDT refunded to wallet', 'Your withdrawal request for {amount} USDT was not approved. Reason: {reason}. The full amount has been returned to your wallet.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
