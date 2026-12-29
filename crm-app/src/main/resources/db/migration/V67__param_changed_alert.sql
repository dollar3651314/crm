-- crm-proto-gap#1 第 4 项 #225 审查 🟡1：后台"系统参数"里 N13 单笔大额门槛、当天累计每档、不接受的国家被改时发安全提醒
-- （SECURITY_ALERT_EMAILS + 全部在职超管，TemplateKey.PARAM_CHANGED，只读）。V6 之后只插新键，中英各一行。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('PARAM_CHANGED', 'zh', 1, '【安全提醒】系统参数被改：{param}', '{operator} 在后台"设置 › 系统参数"把"{param}"从 {before} 改成了 {after}。\n原因：{reason}\n改动已经生效；不是预期中的操作，请马上到后台审计日志核对。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('PARAM_CHANGED', 'en', 1, '[Security alert] System parameter changed: {param}', '{operator} changed "{param}" in Settings > System parameters from {before} to {after}.\nReason: {reason}\nThe change is already in effect. If it was not expected, check the audit log in the admin console immediately.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
