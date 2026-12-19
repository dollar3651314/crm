-- B4-4：出金设置（R-05-02）+ 补单标记。
-- 补单标记只在 B4-3「入金异常 → 发起补差」建调账单时写 1；funds 侧只认 fund_tx.makeup，不反查 provider_callback。
ALTER TABLE fund_tx
  ADD COLUMN makeup TINYINT NOT NULL DEFAULT 0 COMMENT '补单标记：1 = B4-3 入金异常补差产生的调账单' AFTER source;

INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES
  ('withdraw.enabled', '1', UTC_TIMESTAMP(3), NULL),
  ('withdraw.min', '10.00', UTC_TIMESTAMP(3), NULL),
  ('withdraw.max-per-tx', '50000.00', UTC_TIMESTAMP(3), NULL),
  ('withdraw.max-per-day', '100000.00', UTC_TIMESTAMP(3), NULL),
  ('withdraw.makeup-hold-hours', '24', UTC_TIMESTAMP(3), NULL),
  ('withdraw.rate-per-minute', '3', UTC_TIMESTAMP(3), NULL);

-- 限流服务不可用的告警模板（B4-4 AC-05-73；发给 SECURITY_ALERT_EMAILS）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('LIMITER_DOWN', 'zh', 1, '【告警】出金限流服务不可用', '出金提交的限流服务（{service}）不可用，已按不放行处理，客户会看到「系统繁忙，请稍后再试」。请检查 Redis。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('LIMITER_DOWN', 'en', 1, 'Alert: withdrawal rate limiter unavailable', 'The rate limiter for withdrawal submissions ({service}) is unavailable. Submissions are being rejected with "system busy, please try again later". Check Redis.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
