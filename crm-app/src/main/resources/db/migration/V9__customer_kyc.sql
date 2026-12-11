-- 第 2 批 PR-③：客户身份、推广链接、销售分配、钱包（建户即 0.00）、KYC（说明书 01、02、37；技术方案 3.9、3.11、11.2）。
-- 只建本 PR 用到的表；开户单、改杠杆、同步、IB 申请、方案额度等表按 ④⑤ 批各自的迁移加。
-- 邮箱统一小写存 email_lc，唯一键建在它上面（3.1）；证件号加密存，另存 HMAC 盲索引和后 4 位（3.8）。
-- 客户、KYC 单、钱包流水都不能物理删除（30 的 D-4）：程序里没有 DELETE；运行账号逐表授权见 RuntimeGrants；wallet_ledger 另加拦改删触发器（append-only.json）。

CREATE TABLE customer (
  id                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_no         VARCHAR(16)     NOT NULL COMMENT '客户号 KH-服务器日-序号（3.6）',
  email               VARCHAR(254)    NOT NULL COMMENT '注册邮箱（原样，展示用）',
  email_lc            VARCHAR(254)    NOT NULL COMMENT '邮箱小写、去首尾空格：唯一（3.1）',
  name                VARCHAR(64)     NULL COMMENT '注册时填的姓名（AC-02-05 审核页显示；改姓名走重新认证）',
  password_hash       VARCHAR(100)    NOT NULL COMMENT 'BCrypt',
  country_code        CHAR(2)         NOT NULL COMMENT '国家/地区，ISO 3166-1 两位（说明书 01 的 R-01-04）',
  status              VARCHAR(16)     NOT NULL COMMENT 'REGISTERED 已注册（未认证）/ ACTIVE 正常 / DISABLED 已禁用',
  parent_ib_id        BIGINT UNSIGNED NULL COMMENT '上级 IB（注册时按推广链接定，AC-01-01）；空 = 没有上级',
  sales_id            BIGINT UNSIGNED NULL COMMENT '当前销售（首段写在 sales_assignment_log）',
  ref_source          VARCHAR(16)     NOT NULL COMMENT '推广来源：IB 推广链接 / 自然流量 / 后台代客注册',
  promo_code          VARCHAR(24)     NULL COMMENT '注册时用掉的推广码（原样存，便于对账）',
  register_ip         VARCHAR(45)     NULL COMMENT '注册 IP（IPv6 最长 45）',
  email_verified_at   DATETIME(3)     NULL,
  kyc_locked          TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '连续驳回 3 次后锁住（AC-02-07），后台重置后放开（KH-04）',
  kyc_verified_at     DATETIME(3)     NULL COMMENT '认证通过的时刻；撤销认证后清空（AC-02-02）。被禁用的客户通过认证也记，解禁时据此回到已认证（AC-02-59）',
  failed_count        INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '连续密码错误次数（R-01-14）',
  locked_until        DATETIME(3)     NULL COMMENT '锁定到什么时候（5 次错误锁 15 分钟）',
  last_login_at       DATETIME(3)     NULL,
  ftd_at_utc          DATETIME(3)     NULL COMMENT '首次入金时刻（5.7；本批只留列）',
  ftd_deposit_id      BIGINT UNSIGNED NULL COMMENT '当前有效的那笔首次入金（冲正后清空）',
  created_at          DATETIME(3)     NOT NULL,
  updated_by_type     VARCHAR(16)     NOT NULL DEFAULT 'CUSTOMER' COMMENT 'STAFF / CUSTOMER / SYSTEM',
  updated_by          BIGINT UNSIGNED NULL,
  updated_at          DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_customer_no (customer_no),
  UNIQUE KEY uk_customer_email (email_lc),
  KEY idx_customer_sales (sales_id),
  KEY idx_customer_parent_ib (parent_ib_id),
  KEY idx_customer_created (created_at),
  CONSTRAINT fk_customer_parent_ib FOREIGN KEY (parent_ib_id) REFERENCES customer (id),
  CONSTRAINT fk_customer_sales FOREIGN KEY (sales_id) REFERENCES staff (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户（说明书 30；只改状态，不删）';

CREATE TABLE customer_agreement (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id   BIGINT UNSIGNED NOT NULL,
  agreement     VARCHAR(32)     NOT NULL COMMENT 'TERMS 条款 / RISK 风险揭示（说明书 01 的 R-01-01）',
  version       VARCHAR(16)     NOT NULL COMMENT '签署时生效的版本号，文案改了不影响已签的',
  accepted_at   DATETIME(3)     NOT NULL,
  ip            VARCHAR(45)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_customer_agreement (customer_id, agreement, version),
  CONSTRAINT fk_customer_agreement_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '注册协议签署存证（AC-01-01）';

CREATE TABLE customer_email_code (
  id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  email_lc     VARCHAR(254)    NOT NULL COMMENT '发给哪个邮箱（已小写）',
  purpose      VARCHAR(16)     NOT NULL COMMENT 'REGISTER 注册 / RESET 找回密码 / WITHDRAW 出金',
  code_hash    CHAR(64)        NOT NULL COMMENT '验证码的 SHA-256：库里不存明文（AC-01-60）',
  sent_at      DATETIME(3)     NOT NULL,
  expires_at   DATETIME(3)     NOT NULL,
  tries        INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '输错次数，5 次作废（R-01-06）',
  used_at      DATETIME(3)     NULL COMMENT '用掉 / 作废的时刻',
  ip           VARCHAR(45)     NULL,
  PRIMARY KEY (id),
  KEY idx_customer_email_code (email_lc, purpose, sent_at),
  KEY idx_customer_email_code_sent (sent_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户邮箱验证码（只存哈希；5 分钟有效、60 秒 1 次）';

CREATE TABLE customer_session (
  token_hash   CHAR(64)        NOT NULL COMMENT '会话令牌的 SHA-256（令牌原值只在 Cookie 里，和 admin_session 一样）',
  customer_id  BIGINT UNSIGNED NOT NULL,
  issued_at    DATETIME(3)     NOT NULL,
  last_seen_at DATETIME(3)     NOT NULL,
  expires_at   DATETIME(3)     NOT NULL,
  ip           VARCHAR(45)     NULL,
  revoked_at   DATETIME(3)     NULL,
  PRIMARY KEY (token_hash),
  KEY idx_customer_session_customer (customer_id, expires_at),
  CONSTRAINT fk_customer_session_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户登录会话（门户）';

CREATE TABLE customer_login_log (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  email_lc    VARCHAR(254)    NOT NULL COMMENT '登录名（原样存小写；失败时也是它）',
  customer_id BIGINT UNSIGNED NULL,
  ip          VARCHAR(45)     NULL,
  ok          TINYINT(1)      NOT NULL,
  reason      VARCHAR(64)     NULL COMMENT 'WRONG_PASSWORD / LOCKED / IP_LIMIT / DISABLED',
  at_utc      DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_customer_login_log_email (email_lc, at_utc),
  KEY idx_customer_login_log_customer (customer_id, at_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户登录记录（KH-08）';

CREATE TABLE promo_link (
  token_hash   CHAR(64)        NOT NULL COMMENT '推广链接令牌的 SHA-256（Cookie 里放原值，AC-01-56 服务端记 30 天）',
  promo_code   VARCHAR(24)     NOT NULL,
  ib_id        BIGINT UNSIGNED NOT NULL COMMENT '点链接那一刻生效的 IB（IB 换人后按点击时的）',
  first_seen   DATETIME(3)     NOT NULL,
  expires_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (token_hash),
  KEY idx_promo_link_ib (ib_id, expires_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 推广链接的落地记录（30 天，AC-01-56）';

CREATE TABLE ib_node (
  id                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id       BIGINT UNSIGNED NOT NULL COMMENT 'IB 本人也是客户',
  parent_ib_id      BIGINT UNSIGNED NULL COMMENT '上级 IB；空 = 顶层',
  level             TINYINT UNSIGNED NOT NULL COMMENT '第几层，1～5（说明书 10）',
  promo_code        VARCHAR(24)     NULL COMMENT '自己的推广码（大小写不敏感，存大写；IB + 8 位十六进制，不可枚举）；建 IB 时生成',
  status            VARCHAR(16)     NOT NULL COMMENT 'ACTIVE 正常 / SUSPENDED 暂停',
  became_ib_at_utc  DATETIME(3)     NOT NULL,
  created_at        DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ib_node_customer (customer_id),
  UNIQUE KEY uk_ib_node_promo (promo_code),
  KEY idx_ib_node_parent (parent_ib_id),
  CONSTRAINT fk_ib_node_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
  CONSTRAINT fk_ib_node_parent FOREIGN KEY (parent_ib_id) REFERENCES ib_node (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 节点（说明书 30 的 3.11；层级、推广码）';

CREATE TABLE sales_assignment_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id            BIGINT UNSIGNED NOT NULL,
  sales_id               BIGINT UNSIGNED NULL COMMENT '空 = 待分配池（还没有销售）',
  source                 VARCHAR(32)     NOT NULL COMMENT 'PROMO 推广链接归 IB 的销售 / COUNTRY 按国家规则 / POOL 公海 / DEFAULT 默认',
  effective_from_mt5_utc DATETIME        NULL COMMENT '生效起（MT5 时钟 UTC 到秒）；空 = 第一段（客户的第一段，P6）',
  effective_to_mt5_utc   DATETIME        NULL COMMENT '生效止；空 = 生效中（左闭右开，3.5）',
  effective_from_server  DATETIME        NULL,
  effective_from_offset  TINYINT         NULL,
  created_at             DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_sales_assignment_customer (customer_id, effective_from_mt5_utc),
  KEY idx_sales_assignment_sales (sales_id, effective_to_mt5_utc),
  CONSTRAINT fk_sales_assignment_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
  CONSTRAINT fk_sales_assignment_sales FOREIGN KEY (sales_id) REFERENCES staff (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '销售分配段（说明书 12；第一段生效起为空）';

CREATE TABLE wallet (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id BIGINT UNSIGNED NOT NULL,
  kind        VARCHAR(16)     NOT NULL COMMENT 'MAIN 主钱包 / COMMISSION 佣金钱包',
  balance     DECIMAL(18,2)   NOT NULL DEFAULT 0.00,
  frozen      DECIMAL(18,2)   NOT NULL DEFAULT 0.00,
  debt        DECIMAL(18,2)   NOT NULL DEFAULT 0.00 COMMENT '欠款（S-Q27、S-Q39）',
  version     INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '乐观锁',
  created_at  DATETIME(3)     NOT NULL,
  updated_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_wallet_customer_kind (customer_id, kind),
  CONSTRAINT fk_wallet_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
  CONSTRAINT ck_wallet_balance CHECK (balance >= 0),
  CONSTRAINT ck_wallet_frozen CHECK (frozen >= 0 AND frozen <= balance),
  CONSTRAINT ck_wallet_debt CHECK (debt >= 0),
  CONSTRAINT ck_wallet_debt_frozen CHECK (debt = 0 OR balance = frozen)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '钱包（只能经 5.3 的函数改；可用 = balance - frozen）';

CREATE TABLE wallet_ledger (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  wallet_id      BIGINT UNSIGNED NOT NULL,
  fund_tx_id     BIGINT UNSIGNED NULL COMMENT '资金单号（这一批还没有资金单，先留空）',
  kind           VARCHAR(16)     NOT NULL COMMENT 'CREDIT 入账 / FREEZE 冻结 / UNFREEZE 解冻 / SETTLE 结算 / CLAWBACK 扣回 / REPAY 还欠款',
  before_balance DECIMAL(18,2)   NOT NULL,
  delta          DECIMAL(18,2)   NOT NULL,
  after_balance  DECIMAL(18,2)   NOT NULL,
  before_frozen  DECIMAL(18,2)   NOT NULL,
  after_frozen   DECIMAL(18,2)   NOT NULL,
  before_debt    DECIMAL(18,2)   NOT NULL,
  after_debt     DECIMAL(18,2)   NOT NULL,
  at_utc         DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_wallet_ledger_wallet (wallet_id, id),
  CONSTRAINT fk_wallet_ledger_wallet FOREIGN KEY (wallet_id) REFERENCES wallet (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '钱包流水（只增不改，3.10）';

CREATE TRIGGER wallet_ledger_no_update BEFORE UPDATE ON wallet_ledger FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'wallet_ledger is append-only';

CREATE TRIGGER wallet_ledger_no_delete BEFORE DELETE ON wallet_ledger FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'wallet_ledger is append-only';

CREATE TABLE customer_notice (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id BIGINT UNSIGNED NOT NULL,
  event       VARCHAR(32)     NOT NULL COMMENT '事件码（说明书 32 的 E-xx）',
  title_zh    VARCHAR(200)    NOT NULL,
  title_en    VARCHAR(200)    NOT NULL,
  body_zh     VARCHAR(2000)   NOT NULL,
  body_en     VARCHAR(2000)   NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  read_at     DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_customer_notice_customer (customer_id, id),
  CONSTRAINT fk_customer_notice_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户站内信（门户铃铛）';

CREATE TABLE kyc_application (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id    BIGINT UNSIGNED NOT NULL,
  version_no     INT UNSIGNED    NOT NULL COMMENT '第几次提交（AC-02-06）',
  status         VARCHAR(16)     NOT NULL COMMENT 'SUBMITTED 已提交 / APPROVED 已通过 / REJECTED 已驳回 / REVOKED 已撤销',
  doc_type       VARCHAR(16)     NOT NULL COMMENT 'ID_CARD 身份证 / PASSPORT 护照（AC-37-01 两样都认）',
  doc_no_enc     VARBINARY(512)  NOT NULL COMMENT '证件号密文：1 字节密钥版本 + nonce + 密文（AAD = 客户号，11.2）',
  doc_no_hmac    CHAR(64)        NOT NULL COMMENT '证件号盲索引（HMAC-SHA256），查重复证件（3.8）',
  doc_no_last4   VARCHAR(8)      NOT NULL COMMENT '后 4 位，明文只用来显示和人工核对',
  doc_expiry     DATE            NULL COMMENT '证件有效期；护照没有就空（AC-37-03 身份证必填）',
  nationality    CHAR(2)         NULL COMMENT '证件上的国籍（AC-37-05：在不接受名单里，审核页标红但不自动拒）',
  reject_count   INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '累计驳回次数（同一客户算），满 3 次锁住（AC-02-07）',
  reject_items   JSON            NULL COMMENT '逐项驳回原因（AC-02-05）',
  submitted_at   DATETIME(3)     NOT NULL,
  decided_at     DATETIME(3)     NULL,
  decided_by     BIGINT UNSIGNED NULL,
  approval_no    VARCHAR(24)     NULL COMMENT '对应审批单号',
  change_name    TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '这次提交是改姓名后的重新认证（AC-02-58）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_kyc_application_version (customer_id, version_no),
  KEY idx_kyc_application_status (status, submitted_at),
  KEY idx_kyc_application_hmac (doc_no_hmac),
  CONSTRAINT fk_kyc_application_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
  CONSTRAINT fk_kyc_application_decided_by FOREIGN KEY (decided_by) REFERENCES staff (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'KYC 申请（每次提交一行，旧的不改；3.8、3.9）';

CREATE TABLE kyc_doc (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  application_id BIGINT UNSIGNED NOT NULL,
  kind           VARCHAR(24)     NOT NULL COMMENT 'ID_FRONT 人像面 / ID_BACK 国徽面 / PASSPORT 护照资料页 / ADDRESS_PROOF 地址证明',
  file_key       VARCHAR(64)     NOT NULL COMMENT '加密后的文件名（随机键，扩展名固定 .enc）',
  content_type   VARCHAR(64)     NOT NULL COMMENT '上传时的 MIME（只允许 jpg / png / pdf）',
  bytes          INT UNSIGNED    NOT NULL COMMENT '明文大小，最大 10 MB（AC-02-04）',
  uploaded_at    DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_kyc_doc_key (file_key),
  KEY idx_kyc_doc_application (application_id),
  CONSTRAINT fk_kyc_doc_application FOREIGN KEY (application_id) REFERENCES kyc_application (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'KYC 证件文件（只存加密文件键；文件本身在磁盘上加密）';

CREATE TABLE kyc_reject_item (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  application_id BIGINT UNSIGNED NOT NULL,
  item           VARCHAR(32)     NOT NULL COMMENT 'PHOTO 照片 / DOC_NO 证件号 / EXPIRY 有效期 / ADDRESS 地址证明',
  reason_code    VARCHAR(32)     NOT NULL COMMENT 'UNREADABLE 看不清 / EXPIRED 过期 / MISMATCH 与资料不符 / MISSING 缺页',
  reason_text    VARCHAR(500)    NULL COMMENT '审核人补充说明',
  at_utc         DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_kyc_reject_item (application_id, item),
  CONSTRAINT fk_kyc_reject_item_application FOREIGN KEY (application_id) REFERENCES kyc_application (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '逐项驳回原因（一次可以驳回多项，AC-02-05）';

-- 审批类型：KYC 审核（说明书 16；SP-02 是审核权限点，另外都要 SP-01）
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('KYC', 'KYC 审核', 'KYC review', 'SP-02', 1440, 0, 1);

-- 第 2 批新增的客户邮件模板（技术方案 9.2；Amos 2026-12-11 裁决：给 M3 开第三个窄口子。
-- 这里只许 INSERT INTO notify_template (…) VALUES (…) 且只能插新的模板键；建表、触发器仍只能在 V6，UPDATE / DELETE / REPLACE /
-- ON DUPLICATE KEY / INSERT … SELECT 一律拒绝（机器检查 M3，反例见 TemplateSeedTest 和项目地图约定第 9 条）。
-- 客户邮件因此和员工邮件同一套：后台可改（发给客户的），有审计、网址检查、变量截断。安全类模板仍只读。
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_CODE', 'zh', 1, '【crm】你的验证码：{code}', '{code} 是你的 crm 门户验证码，{minutes} 分钟内有效。不是本人操作请忽略这封邮件，也不要转给别人。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_CODE', 'en', 1, 'Your crm verification code: {code}', '{code} is your crm portal verification code. It expires in {minutes} minutes. If this was not you, ignore this email and do not forward it.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_REGISTERED', 'zh', 1, '【crm】注册成功，客户号 {customerNo}', '你的 crm 账户已建好，客户号 {customerNo}。下一步是身份认证，认证通过后才能开户和入金。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_REGISTERED', 'en', 1, 'Your crm account is ready: {customerNo}', 'Your crm account is ready. Customer no.: {customerNo}. Next step is identity verification; you can open a trading account and deposit after it is approved.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_IB_NEW_CUSTOMER', 'zh', 1, '【crm】你的推广链接带来新客户 {customerNo}', '新客户 {customerNo} 通过你的推广链接注册，可以在 IB 门户查看。推广码：{promoCode}。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_IB_NEW_CUSTOMER', 'en', 1, 'You have a new customer {customerNo}', 'A new customer {customerNo} registered through your promotion link. View it in the IB portal. Promo code: {promoCode}.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_KYC_APPROVED', 'zh', 1, '【crm】认证已通过（{customerNo}）', '你的身份认证已通过，现在可以开户和入金。客户号：{customerNo}。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_KYC_APPROVED', 'en', 1, 'Verification approved ({customerNo})', 'Your identity verification has been approved. You can now open a trading account and deposit. Customer no.: {customerNo}.', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_KYC_REJECTED', 'zh', 1, '【crm】认证未通过（{customerNo}）', '你的身份认证未通过，请按门户上写明的原因重新提交。原因：{reason}。客户号：{customerNo}。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_KYC_REJECTED', 'en', 1, 'Verification not approved ({customerNo})', 'Your identity verification was not approved. Please resubmit according to the reason shown in the portal. Reason: {reason}. Customer no.: {customerNo}.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));
