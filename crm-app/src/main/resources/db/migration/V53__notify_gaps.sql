-- 第 6 批 B6-10 通知缺口补齐（说明书 32 的 AC-32-01）。
-- approval_day_total：同一审批人一个服务器日里"通过的金额类审批"累计（技术方案 98 的 N13、说明书 32 的 E-47：跨过 20,000、40,000……每档一次）。
--   通过时 INSERT … ON DUPLICATE KEY UPDATE total = total + 金额（行锁让同一审批人同时通过的两张一个接一个累加），同一事务里读回累计；
--   alerted_tier 记已经提醒到第几档（条件更新只往上走，重跑、同一档不重复发）。只增改，不删。
CREATE TABLE approval_day_total (
  reviewer_id  BIGINT UNSIGNED NOT NULL COMMENT '审批人 staff.id',
  server_day   DATE            NOT NULL COMMENT '服务器日（通过时刻按服务器时间算）',
  total        DECIMAL(18, 2)  NOT NULL DEFAULT 0 COMMENT '当天通过的出金、调账、提佣金额合计（绝对值）',
  alerted_tier INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '已提醒到第几档（1 = 20,000，2 = 40,000……）',
  updated_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (reviewer_id, server_day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审批人当天通过金额累计（N13 / E-47）';

-- E-43（06 的 R-06-06、AC-06-60）：划转找到单号但金额不一致 → 高级提醒发提醒邮箱"资金单状态不明"那一类。只读（TemplateKey.FUND_ALERT 归 SECURITY 只为不能改）；只插新键。
-- N13（E-46、E-47、E-48）：安全类提醒，只发 SECURITY_ALERT_EMAILS。只读（TemplateKey.N13_ALERT）；只插新键。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('FUND_ALERT', 'zh', 1, '【{level}提醒】{what}', '{detail}\n请到后台首页待办处理（资金单已转待人工，钱仍冻结）。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('FUND_ALERT', 'en', 1, '[{level} alert] {what}', '{detail}\nPlease handle it from the to-do list on the admin home page (the order is waiting for a manual check; the funds stay frozen).', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('N13_ALERT', 'zh', 1, '【安全提醒】{what}', '{detail}\n这只是提醒，操作已照常生效；不是预期中的操作，请马上到后台审计日志核对。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('N13_ALERT', 'en', 1, '[Security alert] {what}', '{detail}\nThis is only an alert; the action has already taken effect. If it was not expected, check the audit log in the admin console immediately.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
