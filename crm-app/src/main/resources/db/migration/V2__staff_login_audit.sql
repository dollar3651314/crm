-- 第 1 批 B：员工登录（IP 白名单 → 密码 → 2FA）、会话、锁定、重置 2FA、审计（技术方案 8.1、8.6、11.7；说明书 14、33）。
-- 角色的权限点、数据范围的判断在第 1 批 C 接上（role_permission 等表那时加）；这里只建角色表和 7 个预置角色，员工要挂一个角色。
-- 时间一律存 UTC（DATETIME(3)），服务器时间在显示时换算（技术方案 10）。

CREATE TABLE role (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  code        VARCHAR(32)     NULL COMMENT '预置角色的代码（sa 超管、cs 客服、op 运营、fn 财务、rk 风控、sl 销售、slm 销售主管）；新建的角色为空',
  name        VARCHAR(64)     NOT NULL COMMENT '角色名，唯一（R-14-02）',
  data_scope  VARCHAR(16)     NOT NULL COMMENT 'ALL 全部 / TEAM 本团队 / OWN 名下（R-31-02）',
  builtin     TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '1 = 预置',
  status      VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 启用 / DISABLED 已停用',
  version     INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '乐观锁（两个超管同时改，AC-14-60）',
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_role_name (name),
  UNIQUE KEY uk_role_code (code)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '角色（说明书 14、31）';

INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES
  ('sa', '超管', 'ALL', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('cs', '客服', 'ALL', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('op', '运营', 'ALL', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('fn', '财务', 'ALL', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('rk', '风控', 'ALL', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('sl', '销售', 'OWN', 1, 'ACTIVE', UTC_TIMESTAMP(3)),
  ('slm', '销售主管', 'TEAM', 1, 'ACTIVE', UTC_TIMESTAMP(3));

CREATE TABLE staff (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  email              VARCHAR(254)    NOT NULL COMMENT '登录邮箱（原样）',
  email_lc           VARCHAR(254)    NOT NULL COMMENT '邮箱小写、去首尾空格：唯一（R-14-05），也用于"本人"校验（S-Q54）',
  name               VARCHAR(64)     NOT NULL,
  role_id            BIGINT UNSIGNED NOT NULL,
  status             VARCHAR(16)     NOT NULL COMMENT 'INVITED 已邀请 / ACTIVE 在职 / DISABLED 已禁用',
  password_hash      VARCHAR(100)    NULL COMMENT 'BCrypt',
  totp_secret_enc    VARBINARY(128)  NULL COMMENT '2FA 密钥，AES-GCM 加密（CRM_TOTP_KEY），任何页面都看不到（MG-4）',
  totp_pending_enc   VARBINARY(128)  NULL COMMENT '正在重新绑定的新密钥（绑好才换上去）',
  totp_last_step     BIGINT          NULL COMMENT '最后用过的 30 秒时间步：同一个码只能用一次',
  totp_reset_at      DATETIME(3)     NULL COMMENT '重置 2FA 的时刻；重新绑好后清空；满 24 小时没绑 → 这次重置作废（8.1）',
  failed_count       INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '连续错误次数（密码错、2FA 错合计，R-14-07）',
  locked_until       DATETIME(3)     NULL,
  perm_version       INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '改角色、改角色的权限点时 +1（"权限已变更"提示，8.2）',
  linked_customer_id BIGINT UNSIGNED NULL COMMENT '手动关联的客户号（S-Q54 本人校验，8.5）',
  last_login_at      DATETIME(3)     NULL,
  created_at         DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_staff_email (email_lc),
  KEY idx_staff_role (role_id),
  CONSTRAINT fk_staff_role FOREIGN KEY (role_id) REFERENCES role (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工（说明书 14）';

CREATE TABLE admin_session (
  token_hash     CHAR(64)        NOT NULL COMMENT '会话令牌的 SHA-256（令牌原值只在 Cookie 里）',
  staff_id       BIGINT UNSIGNED NOT NULL,
  created_at     DATETIME(3)     NOT NULL,
  expires_at     DATETIME(3)     NOT NULL COMMENT '登录满 12 小时（R-14-07，P25）',
  last_active_at DATETIME(3)     NOT NULL COMMENT '兜底用：最后活动时刻精确值在 Redis，这里最多 1 分钟落一次',
  revoked_at     DATETIME(3)     NULL COMMENT '退出、禁用、改密码、重置 2FA 时写（2.7）',
  ip             VARCHAR(45)     NOT NULL,
  perm_version   INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '登录（或上次提示）时员工的 perm_version',
  PRIMARY KEY (token_hash),
  KEY idx_admin_session_staff (staff_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '后台会话';

CREATE TABLE admin_login_ticket (
  ticket_hash CHAR(64)        NOT NULL COMMENT '密码验过之后、2FA（或重新绑定）之前的凭据，SHA-256',
  staff_id    BIGINT UNSIGNED NOT NULL,
  purpose     VARCHAR(16)     NOT NULL COMMENT 'TOTP 输 2FA 码 / REBIND 重新绑定 2FA',
  created_at  DATETIME(3)     NOT NULL,
  expires_at  DATETIME(3)     NOT NULL,
  used_at     DATETIME(3)     NULL,
  email_verified_at DATETIME(3) NULL COMMENT '重新绑定：邮箱验证码验过的时刻（验过才发新密钥）',
  ip          VARCHAR(45)     NOT NULL,
  PRIMARY KEY (ticket_hash),
  KEY idx_login_ticket_staff (staff_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '登录第二步的凭据（10 分钟）';

CREATE TABLE login_log (
  id        BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  staff_id  BIGINT UNSIGNED NULL COMMENT '邮箱对不上任何员工时为空',
  email_lc  VARCHAR(254)    NOT NULL,
  at        DATETIME(3)     NOT NULL,
  ip        VARCHAR(45)     NOT NULL,
  result    VARCHAR(24)     NOT NULL COMMENT 'SUCCESS 成功 / IP_DENIED 白名单外 / BAD_PASSWORD 密码错 / BAD_TOTP 2FA 错 / LOCKED 已锁定 / RESET_EXPIRED 2FA 重置已过期 / NOT_ACTIVE 未激活或已禁用',
  PRIMARY KEY (id),
  KEY idx_login_log_staff (staff_id, at),
  KEY idx_login_log_at (at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工登录日志（14.5，保留 180 天）';

CREATE TABLE staff_email_code (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  staff_id   BIGINT UNSIGNED NOT NULL,
  purpose    VARCHAR(16)     NOT NULL COMMENT 'REBIND 重新绑定 2FA',
  code_hash  CHAR(64)        NOT NULL COMMENT '6 位码的 SHA-256（码不进库、不进日志）',
  created_at DATETIME(3)     NOT NULL,
  expires_at DATETIME(3)     NOT NULL COMMENT '5 分钟',
  attempts   INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '错 5 次作废',
  used_at    DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_staff_email_code (staff_id, purpose, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '员工的邮箱验证码（重新绑定 2FA 时，R-14-11）';

CREATE TABLE admin_ip_allow (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  cidr       VARCHAR(64)     NOT NULL COMMENT 'IP 或网段，IPv4 / IPv6',
  note       VARCHAR(128)    NOT NULL DEFAULT '',
  created_by BIGINT UNSIGNED NOT NULL,
  created_at DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_admin_ip_allow (cidr)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '后台登录 IP 白名单（超管填；为空 = 不限制，原型 v6）';

CREATE TABLE audit_log (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  actor_type  VARCHAR(16)     NOT NULL COMMENT 'STAFF 员工 / SYSTEM 系统 / SERVER_CMD 服务器命令 / TEST_ADMIN 测试管理员 / CUSTOMER 客户',
  actor_id    BIGINT UNSIGNED NULL,
  actor_name  VARCHAR(128)    NOT NULL COMMENT '显示用：员工姓名、"系统"、"服务器命令·<姓名>"',
  at_utc      DATETIME(3)     NOT NULL,
  category    VARCHAR(32)     NOT NULL COMMENT '登录、员工、设置、资金……（33）',
  object_type VARCHAR(32)     NULL,
  object_id   VARCHAR(64)     NULL,
  action      VARCHAR(64)     NOT NULL,
  before_json JSON            NULL COMMENT '敏感字段只写"已改"（SJ-3）',
  after_json  JSON            NULL,
  extra_json  JSON            NULL COMMENT '服务器命令的登录身份、SSH 公钥指纹等',
  ip          VARCHAR(45)     NULL,
  reason      VARCHAR(500)    NULL,
  high_risk   TINYINT(1)      NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  KEY idx_audit_cat_at (category, at_utc),
  KEY idx_audit_obj_at (object_type, object_id, at_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '审计：只增不改不删（SJ-6）';

CREATE TABLE mail_outbox (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  kind       VARCHAR(32)     NOT NULL COMMENT '邮件类别：E49_RESET 2FA 被重置 / E49_REBOUND 已重新绑定 / E49_ALERT 安全提醒 / STAFF_CODE 员工邮箱验证码',
  to_addr    VARCHAR(254)    NOT NULL,
  subject    VARCHAR(200)    NOT NULL,
  body       TEXT            NULL COMMENT '发出后清空（验证码不长期留在库里，MG-10）',
  status     VARCHAR(16)     NOT NULL COMMENT 'PENDING 待发 / SENDING 发送中 / SENT 已发 / FAILED 失败',
  attempts   INT UNSIGNED    NOT NULL DEFAULT 0,
  next_at    DATETIME(3)     NOT NULL,
  created_at DATETIME(3)     NOT NULL,
  sent_at    DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_mail_outbox_status (status, next_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '邮件发送队列（技术方案 9.1 的简化版：和业务同一事务写，发送任务每 2 秒取一次；1、5 分钟后各重试一次）';

-- 审计只增（8.6）：改、删一律拦（迁移账号有权限也拦）。CI 的迁移检查不许删这两个触发器
CREATE TRIGGER audit_log_no_update BEFORE UPDATE ON audit_log FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'audit_log is append-only';

CREATE TRIGGER audit_log_no_delete BEFORE DELETE ON audit_log FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'audit_log is append-only';
