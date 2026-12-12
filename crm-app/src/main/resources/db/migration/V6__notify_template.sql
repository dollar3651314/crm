-- 第 1 批 D3b：通知模板（说明书 32 的 TZ-3、TZ-4，技术方案 9.2；D3 方案 Q1～Q10 按默认值，Amos 12-10）。
-- 原来写死在代码里的 10 段邮件正文搬进这张表（STAFF_NEW 拆成"新建员工"和"服务器命令建首位超管"两个模板键，Q1）；每个模板键中文、英文各一行，先中文后英文。
-- 邮件仍是中英双语同一封（Q3）：主题 = 中文主题 + " / " + 英文主题，正文 = 中文正文 + 空一行 + 英文正文（TemplateMailer）。
-- 每次保存是新版本行（版本号 +1，中英两行同一个版本号），不改旧行：只增（db/append-only.json），运行账号只有 SELECT、INSERT，另加拦改删触发器。
-- 唯一键 (template_key, lang, version)：两人同时基于同一版保存，后插入的撞唯一键，回 409 TEMPLATE_CHANGED（D3 方案关键决定 5）。
-- 变量写法 {name}（单花括号），每段用到哪些变量、哪些必须有，以代码里的 notify.api.TemplateKey 为准；种子和它对得上由 TemplateSeedTest（机器检查 M3）核对。
-- 主题最多 200 个字、正文最多 4000 个字（按字算；列是字符数，utf8mb4）。
-- 发给员工本人的 4 个模板，正文后面由代码按模板固定加一句（TemplateKey.fixedTail，后台改不掉；Amos 2026-12-11 定的文字，见项目地图），种子里不再写同类的句子（邀请信原来的"不是你申请的请忽略这封邮件。"删了）；发给安全提醒邮箱的 6 个模板后台不能改（Amos 12-11 定）。

CREATE TABLE notify_template (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  template_key    VARCHAR(32)     NOT NULL COMMENT '模板键，见 notify.api.TemplateKey',
  lang            VARCHAR(8)      NOT NULL COMMENT 'zh / en',
  version         INT UNSIGNED    NOT NULL COMMENT '第几版；种子是 1，每次保存 +1，中英同一个版本号',
  subject         VARCHAR(200)    NOT NULL,
  body            VARCHAR(4000)   NOT NULL,
  created_by_type VARCHAR(16)     NOT NULL COMMENT 'SYSTEM（种子）/ STAFF',
  created_by_id   BIGINT UNSIGNED NULL,
  created_at      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_notify_template_ver (template_key, lang, version)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '通知模板（每次保存一个新版本；只增不删）';

CREATE TRIGGER notify_template_no_update BEFORE UPDATE ON notify_template FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notify_template is append-only';

CREATE TRIGGER notify_template_no_delete BEFORE DELETE ON notify_template FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'notify_template is append-only';

-- 种子：版本 1，先中文后英文
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('STAFF_INVITE', 'zh', 1, '邀请你加入 crm 内部后台', '{name}，你好：

你被邀请使用 crm 内部后台（角色：{role}）。请在 {deadline}（服务器时间）前打开下面的链接，设置密码并绑定 2FA（Authenticator），绑好才能登录：
{link}

链接只能用一次，不要转发给别人。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_INVITE', 'en', 1, 'Invitation to the crm admin console', 'Hello {name},

You have been invited to the crm admin console as {role}. Open the link before {deadline} (server time) to set your password and bind 2FA:
{link}

The link works once. Do not forward it.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_CODE', 'zh', 1, 'crm 内部后台：重新绑定 2FA 的邮箱验证码', '你正在重新绑定 crm 内部后台的 2FA，验证码：{code}（5 分钟内有效）。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_CODE', 'en', 1, 'Verification code', 'You are re-binding 2FA for the crm admin console. Verification code: {code} (valid for 5 minutes).', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_REBOUND', 'zh', 1, '你的 2FA 已重新绑定', '你的 crm 内部后台 2FA 已重新绑定。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_REBOUND', 'en', 1, 'Your 2FA has been re-bound', 'Your 2FA for the crm admin console has been re-bound.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_RESET', 'zh', 1, '你的 2FA 已被重置', '你的 crm 内部后台 2FA 已被重置，下次登录要先验邮箱验证码、再重新绑定（24 小时内要绑好，过期要再找超管重置）。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_RESET', 'en', 1, 'Your 2FA has been reset', 'Your 2FA for the crm admin console has been reset. Next time you sign in, verify your email and bind a new authenticator within 24 hours.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_ALERT', 'zh', 1, '【安全提醒】员工 2FA 被重置', '{operator} 重置了员工 #{staffId}（{email}）的 2FA，原因：{reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('E49_ALERT', 'en', 1, 'Staff 2FA reset', '{operator} reset the 2FA of staff #{staffId} ({email}). Reason: {reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_NEW', 'zh', 1, '【安全提醒】新建后台员工', '{operator} 新建了员工 #{staffId}（{email}，角色：{role}），原因：{reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_NEW', 'en', 1, 'New staff account', '{operator} created staff #{staffId} ({email}, role: {role}). Reason: {reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_NEW_INIT', 'zh', 1, '【安全提醒】服务器命令建了首位超管', '{operator} 用服务器命令给 {email} 发了超管邀请（员工 #{staffId}）', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_NEW_INIT', 'en', 1, 'First super admin created', '{operator} issued a super admin invitation for {email} (staff #{staffId}) from the server.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_ROLE', 'zh', 1, '【安全提醒】后台员工改了角色', '{operator} 把员工 #{staffId} 的角色从「{fromRole}」改成「{toRole}」，原因：{reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('STAFF_ROLE', 'en', 1, 'Staff role changed', '{operator} changed the role of staff #{staffId} from {fromRole} to {toRole}. Reason: {reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ROLE_PERMS', 'zh', 1, '【安全提醒】角色加了权限点', '{operator} 给角色「{role}」加了权限点：{perms}，原因：{reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ROLE_PERMS', 'en', 1, 'Role permissions added', '{operator} added permissions to role {role}: {perms}. Reason: {reason}', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CERT_EXPIRY', 'zh', 1, '【安全提醒】crm 证书快到期', 'crm 的 HTTPS 证书（{domain}）14 天内到期或已过期：{notAfter}。
自动续期可能没成功，请在服务器上看 certbot 的续期日志（journalctl -u certbot），按项目地图"环境"一节处理。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CERT_EXPIRY', 'en', 1, 'TLS certificate expiring soon', 'The TLS certificate for {domain} expires within 14 days ({notAfter}). Automatic renewal may have failed; check the certbot renewal log on the server.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_TEST', 'zh', 1, '已加入 crm 提醒', '你的邮箱已加入 crm 的「{category}」提醒收件人。这是一封测试邮件，收到即说明能正常收信。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_TEST', 'en', 1, 'Added to crm alerts', 'Your address is now on the recipient list for crm alerts ({category}). This is a test email; receiving it means delivery works.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_CHANGED', 'zh', 1, '安全提醒：提醒收件人被改', '{operator} 在「{category}」{action}了提醒收件人 {email}。若不是本人操作，请立即检查设置。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('ALERT_CHANGED', 'en', 1, 'Security alert: alert recipients changed', '{operator} {action} the alert recipient {email} for {category}. If this was not you, check the settings now.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
