-- 第 2 批开户 / 改杠杆 / 改 MT5 密码的后端缺口：开户成功的客户邮件（说明书 32 的 E-08、03 的 R-03-13：只写登录号和服务器名，不写密码）。
-- 只插一个新模板键（M3：V6 之后的迁移只许插新键，TemplateSeedTest 核对）；站内信不走模板表（和 KYC、注册的站内信同一写法）。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_MT_OPENED', 'zh', 1, '【crm】MT5 交易账号已开通（{login}）', '你的 MT5 交易账号已开通。登录号：{login}，服务器：{server}。请先在门户的"交易账号"页设置 MT5 主密码，再用新密码登录 MT5。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_MT_OPENED', 'en', 1, 'Your MT5 trading account is ready ({login})', 'Your MT5 trading account is ready. Login: {login}, server: {server}. Set your MT5 main password on the Accounts page of the portal first, then log in to MT5 with it.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
