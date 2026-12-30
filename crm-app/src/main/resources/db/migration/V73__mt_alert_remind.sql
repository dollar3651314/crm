-- crm-proto-gap-2 新 15（验收清单 N3.12）：提醒一直没确认，每天再发一封"已经 N 天没确认"。
-- mail_route：当初发信给谁（提醒邮箱的类别，逗号分隔，加 SEC 表示安全提醒邮箱）；空 = 这条当初就不发信（例如 MT5 账号变更提醒），也不每天再提醒。
-- reminded_at：最近一次"还没确认"再提醒的时刻（空 = 还没再提醒过，从 mailed_at 起算满 24 小时）；remind_count：再提醒过几次。
ALTER TABLE mt_alert
  ADD COLUMN mail_route   VARCHAR(64)  NULL COMMENT '发信时的收件人：提醒邮箱类别逗号分隔（MT5 / NORULE / …），SEC = 安全提醒邮箱；空 = 不发信也不每天再提醒',
  ADD COLUMN reminded_at  DATETIME(3)  NULL COMMENT '最近一次"已经 N 天没确认"再提醒的时刻（UTC）',
  ADD COLUMN remind_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '再提醒过几次';
