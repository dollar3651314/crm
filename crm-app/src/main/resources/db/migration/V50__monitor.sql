-- 第 6 批 B6-7（技术方案 13.7、4.9 运行监控、4.10、7.5）：监控计数、监控告警邮件模板。
-- monitor_count：按（种类、UTC 整点小时）计数（TopUP 回调验签失败、限流 429 按全站 / IP / 网段），只用
--   INSERT … ON DUPLICATE KEY UPDATE n = n + 1 累加，不先读再写；种类以 GATE: 开头的行是"这一小时这件事已经提醒过"的闸（插进去 = 拿到这一小时的名额，
--   撞主键 = 已经有人提醒过，两个实例同时判只一个拿到）。监控任务每轮删 8 天前的行。
CREATE TABLE monitor_count (
  kind     VARCHAR(96)  NOT NULL COMMENT '种类（例如 TOPUP_SIG_FAIL、RL429:IP:203.0.113.5、GATE:MON_GW:gateway）',
  hour_utc DATETIME     NOT NULL COMMENT 'UTC 整点',
  n        INT UNSIGNED NOT NULL DEFAULT 0,
  PRIMARY KEY (kind, hour_utc),
  KEY idx_monitor_count_hour (hour_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '监控计数（13.7；唯一 (kind, hour_utc)，只 upsert）';

-- 监控告警邮件（13.7"发给谁"列、Q9 默认）：发给提醒邮箱某几类 + / 或 SECURITY_ALERT_EMAILS（mtsync 的 MtAlerts.raiseMonitor 合并去重后一起发）。
-- 只读（TemplateKey.MONITOR_ALERT 归 SECURITY 只为不能改）；变量 level（高级 / 普通）、what（一句话）、detail（详情），中英一封。只插新键。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('MONITOR_ALERT', 'zh', 1, '【{level}提醒】{what}', '{detail}\n请到后台 MT5 › 提醒查看。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('MONITOR_ALERT', 'en', 1, '[{level} alert] {what}', '{detail}\nSee the admin console under MT5 › Alerts.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
