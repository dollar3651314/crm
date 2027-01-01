-- crm-batch-b#1（遗留 资金 B7，AC-01-64 告警那一半）：验证码路径的限流服务不可用时发安全提醒。
-- LIMITER_DOWN（V31）的正文写死"出金提交"，V6 之后只能插新键，另加 CODE_LIMITER_DOWN，中英各一行；安全提醒模板只读（TemplateKey.Audience.SECURITY）。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CODE_LIMITER_DOWN', 'zh', 1, '【告警】验证码限流服务不可用', '验证码的限流服务（{service}）不可用，已按不放行处理：这段时间发验证码、核对验证码都会看到「系统繁忙，请稍后再试」。请检查 Redis。同一类告警 10 分钟内只发一封。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CODE_LIMITER_DOWN', 'en', 1, 'Alert: verification-code rate limiter unavailable', 'The rate limiter for verification codes ({service}) is unavailable. Sending and checking codes are being rejected with "system busy, please try again later". Check Redis. This alert is sent at most once every 10 minutes per path.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
