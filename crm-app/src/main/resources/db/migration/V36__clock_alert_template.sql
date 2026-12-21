-- B147（说明书 32 的 E-40"时钟偏差异常、暂停算佣 → 提醒邮箱：高级，立即发"；技术方案 10.5 末段）：时钟告警邮件模板，发给提醒邮箱"MT5 异常"那一类。
-- 只读（TemplateKey.CLOCK_ALERT 归 SECURITY 只为不能改）；变量 level（高级 / 普通）、what（一句话）、detail（详情）由 mtsync 的 ClockAlerts 给。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CLOCK_ALERT', 'zh', 1, '【{level}提醒】{what}', '{detail}\n请到后台 MT5 › 提醒处理；审批不受影响。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CLOCK_ALERT', 'en', 1, '[{level} alert] {what}', '{detail}\nHandle it in the admin console under MT5 › Alerts. Approvals are not affected.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
