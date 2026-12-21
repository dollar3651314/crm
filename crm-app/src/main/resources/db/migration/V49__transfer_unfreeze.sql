-- 第 6 批 B6-6 划转对账（R-06-07、N12 ⑤、技术方案 7.3 最后一段）：财务标失败的钱包 → MT5 单（状态 FAILED、钱仍冻结），
-- 次日对账两个条件都满足（D 日整天补拉完成标记对得上、按 CRM#单号实时查 MT5 查不到）才解冻；解冻的时刻记在这里，空 = 还冻着。
-- 选"加列"不加新状态（任务书 -4 B6-6 二选一）：单子状态仍是 FAILED（作废），不用改状态转换表和各处状态列表。
ALTER TABLE fund_tx
  ADD COLUMN unfrozen_at_utc DATETIME(3) NULL COMMENT '标失败的钱包→MT5 单日对账后解冻的时刻（B6-6；空 = 还冻着）';

-- E-44（说明书 32-2：客户站内信"x 已退回可用"，只发站内信、不发邮件）：中英模板进模板表（开发计划 05 第 4 节"每个事件随它所在的批次做中英两份模板"），
-- 主题 = 站内信标题，正文 = 站内信正文（Templates.renderNotice）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_TRANSFER_RETURNED', 'zh', 1, '划转金额已退回可用', '划转到交易账号 {login} 的 {amount} 经对账确认没有到账，已退回钱包可用余额。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_TRANSFER_RETURNED', 'en', 1, 'Transfer amount returned', '{amount} for trading account {login} was not received by MT5 (confirmed by reconciliation) and is available in your wallet again.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
