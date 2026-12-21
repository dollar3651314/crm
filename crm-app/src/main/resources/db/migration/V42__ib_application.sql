-- 第 5 批 B5-6 IB 申请、邀请下级 IB（任务书 -5 B5-6；说明书 07 的 R-07-01～R-07-17；技术方案 3.11 的 ib_application、6.6a）。
-- V40 是 B5-4、V41 是 B5-5，取 V42。

CREATE TABLE ib_application (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_no           VARCHAR(24)     NOT NULL COMMENT '单号 = 审批单号（审批类型 IB_APPLY）',
  request_id         VARCHAR(64)     NULL COMMENT '发起请求的幂等号（页面生成；同一个号重复提交只建一张）',
  status             VARCHAR(16)     NOT NULL COMMENT 'PENDING 在审（待领取 / 审核中看审批单）/ APPROVED 已通过 / REJECTED 已驳回 / WITHDRAWN 已撤回',
  customer_id        BIGINT UNSIGNED NOT NULL COMMENT '要升级为 IB 的客户',
  source             VARCHAR(16)     NOT NULL COMMENT 'ADMIN 后台发起 / INVITE IB 邀请（发起人"系统"）',
  inviter_ib_id      BIGINT UNSIGNED NULL COMMENT 'IB 邀请：邀请人（ib_node.id）',
  initiator_staff_id BIGINT UNSIGNED NULL COMMENT '后台发起：发起的员工',
  parent_ib_id       BIGINT UNSIGNED NULL COMMENT '拟定上级（ib_node.id；空 = 成为顶级 IB）；审核人第 1 步可改',
  plan_id            BIGINT UNSIGNED NOT NULL COMMENT '方案（有上级 = 上级的方案，只读；成为顶级 = 可选）',
  draft_json         JSON            NOT NULL COMMENT '{members:[顶级 → 上级], rows:[{group, symbolGroup, symbol, values:[每层一个，顶级 → 新 IB]}]}',
  rev                INT UNSIGNED    NOT NULL DEFAULT 1 COMMENT '改一次加一（审核人保存草稿；页面带着它保存，别人刚改过就 409）',
  reason             VARCHAR(500)    NULL COMMENT '发起原因',
  reject_reason      VARCHAR(500)    NULL,
  ib_id              BIGINT UNSIGNED NULL COMMENT '通过后：新 IB（ib_node.id）',
  effective_mt5_utc  DATETIME        NULL COMMENT '通过的生效时刻（EffectiveTime.forReview）',
  effective_server   DATETIME        NULL,
  effective_offset   TINYINT         NULL,
  created_at         DATETIME(3)     NOT NULL,
  updated_at         DATETIME(3)     NOT NULL,
  finished_at        DATETIME(3)     NULL,
  open_customer_id   BIGINT UNSIGNED AS (CASE WHEN status = 'PENDING' THEN customer_id END) STORED COMMENT '同一客户同时只能一张在审（R-07-03）',
  PRIMARY KEY (id),
  UNIQUE KEY uk_ib_application_no (order_no),
  UNIQUE KEY uk_ib_application_request (request_id),
  UNIQUE KEY uk_ib_application_open (open_customer_id),
  KEY idx_ib_application_customer (customer_id, created_at),
  KEY idx_ib_application_inviter (inviter_ib_id, created_at),
  KEY idx_ib_application_status (status, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 申请单（审批单的一种，不能删，3.1a）';

-- 审核权限 SP-08，时限 1440 分钟（任务书 -5 B5-6）
INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('IB_APPLY', 'IB 申请', 'IB application', 'SP-08', 1440, 0, 1);

-- E-22 IB 申请通过：客户收邮件"你已成为 IB"（说明书 32-2；站内信另写 customer_notice）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_IB_APPROVED', 'zh', 1, '【crm】你已成为 IB', '你已成为 IB，推广码 {promoCode}。登录门户后在"推广链接"里可以复制你的推广链接。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_IB_APPROVED', 'en', 1, 'You are now an IB', 'You are now an IB. Your promo code is {promoCode}. Sign in to the portal and open "Promo links" to copy your link.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));

-- "邀请下级 IB"链接（R-07-05、AC-07-03、AC-01-03）：和普通推广链接共用 promo_link，多记一列"链接种类"
ALTER TABLE promo_link ADD COLUMN kind VARCHAR(8) NOT NULL DEFAULT 'CUSTOMER' COMMENT 'CUSTOMER 普通推广链接 / SUB_IB 邀请下级 IB 链接';
-- 邀请链接用单独的邀请码（不是推广码加个参数）：推广码是公开的，加参数谁都能拼出"邀请链接"给自己生成申请单；邀请码只在 IB 本人的门户里给
ALTER TABLE ib_node ADD COLUMN invite_code VARCHAR(24) NULL COMMENT '"邀请下级 IB"链接的码（IV + 12 位十六进制，第一次打开邀请页时生成）',
  ADD UNIQUE KEY uk_ib_node_invite (invite_code);
