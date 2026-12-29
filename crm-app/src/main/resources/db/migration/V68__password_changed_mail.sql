-- crm-pwd-notify#1：门户改登录密码成功后给客户发安全通知（找回密码、"我的 › 安全"改密码都走 PortalAuthService.resetPassword）。
-- V6 之后只插新键，中英各一行。时间是服务器时间到分钟；IP 只写大致范围（IPv4 /24、IPv6 /48），没有城市级地点（没有 GeoIP 库）。
-- 不带任何链接（尤其不带能直接重置密码的链接）；固定结尾"这不是你本人的操作？请马上联系客服。"由 TemplateKey 加，正文不再写。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_PASSWORD_CHANGED', 'zh', 1, '【crm】你的登录密码已修改', '你的 crm 门户登录密码已修改。\n时间：{time}（服务器时间）\n操作来自的网络（IP 大致范围）：{ipArea}\n为了安全，所有已登录的设备都已退出，请用新密码重新登录。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_PASSWORD_CHANGED', 'en', 1, 'Your login password was changed', 'The password for your crm portal account was changed.\nTime: {time} (server time)\nNetwork (approximate IP range): {ipArea}\nFor your security, all signed-in devices have been signed out. Sign in again with your new password.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
