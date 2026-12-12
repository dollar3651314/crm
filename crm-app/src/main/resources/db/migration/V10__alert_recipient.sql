-- D4-c：提醒邮箱（需求 08 的 R-08-12、AC-08-56；技术方案 09 的 9.1、9.3；原型 ⑧-9）
-- 类别 + 邮箱唯一；测试邮件的结果不存状态，读的时候按 test_mail_id 去 发件箱 取最终状态（发送中 / 已发 / 发送失败）
CREATE TABLE alert_recipient (
  id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  category     VARCHAR(16)     NOT NULL COMMENT 'MT5 / RECON / UNK / NORULE / PAYOUT / SIG（⑥ 的 6 类）',
  email        VARCHAR(254)    NOT NULL COMMENT '和接口输入上限一致',
  test_mail_id BIGINT UNSIGNED NULL COMMENT '最近一封测试邮件在 发件箱 的 id；没发过是 NULL',
  created_by   BIGINT UNSIGNED NULL COMMENT '谁加的（staff.id）',
  created_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_alert_recipient (category, email),
  KEY idx_alert_recipient_cat (category, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '提醒邮箱（每类至少 1 个）';

-- M3 窄口子：只认
