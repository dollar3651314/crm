-- D4-c：提醒邮箱（需求 08 的 R-08-12、AC-08-56；技术方案 09 的 9.1、9.3；原型 ⑧-9）
-- 类别 + 邮箱唯一；邮箱一律存小写（AlertRecipientService.email 入库前转小写，A@x 和 a@x 算同一个）。
-- 测试邮件的结果不存状态，读的时候按 test_mail_id 去发件箱取最终状态（发送中 / 已发 / 发送失败）
CREATE TABLE alert_recipient (
  id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  category     VARCHAR(16)     NOT NULL COMMENT 'MT5 / RECON / UNK / NORULE / PAYOUT / SIG（⑥ 的 6 类）',
  email        VARCHAR(254)    NOT NULL COMMENT '小写；和接口输入上限一致（254）',
  test_mail_id BIGINT UNSIGNED NULL COMMENT '最近一封测试邮件在 发件箱 的 id；没发过是 NULL',
  created_by   BIGINT UNSIGNED NULL COMMENT '谁加的（staff.id）',
  created_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_alert_recipient (category, email),
  KEY idx_alert_recipient_cat (category, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '提醒邮箱（每类至少 1 个）';

-- 两个只读模板（安全类，后台不能改）：测试邮件"已加入 crm 提醒"（E-32）、安全提醒"提醒收件人被改"（技术方案 4.9）。
-- 项目地图约定第 9 条窄口子 ③：V6 之后只许 INSERT INTO notify_template (列…) VALUES (…) 插新的模板键（机器检查 M3，TemplateSeedTest）。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('ALERT_TEST', 'zh', 1, '已加入 crm 提醒', '你的邮箱已加入 crm 的「{category}」提醒收件人。这是一封测试邮件，收到即说明能正常收信。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_TEST', 'en', 1, 'Added to crm alerts', 'Your address is now on the recipient list for crm alerts ({category}). This is a test email; receiving it means delivery works.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_CHANGED', 'zh', 1, '安全提醒：提醒收件人被改', '{operator} 在「{category}」{action}了提醒收件人 {email}。若不是本人操作，请立即检查设置。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_CHANGED', 'en', 1, 'Security alert: alert recipients changed', '{operator} {action} the alert recipient {email} for {category}. If this was not you, check the settings now.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
