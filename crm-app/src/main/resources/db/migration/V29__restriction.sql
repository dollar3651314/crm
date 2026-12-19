-- 第 4 批 B4-2：客户限制（说明书 17.5、R-17-01 / R-17-02）。本批只做「限制出金」；
-- 冻结佣金（第 5 批）、禁开新账号（不在第 4 批）只在类型列留位置，不开入口。
CREATE TABLE restriction (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id        BIGINT UNSIGNED NOT NULL,
  type               VARCHAR(24)     NOT NULL COMMENT 'WITHDRAWAL 限制出金 / COMMISSION_FREEZE 冻结佣金 / OPEN_ACCOUNT_BAN 禁开新账号',
  status             VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 生效中 / RELEASED 已解除',
  reason             VARCHAR(500)    NOT NULL COMMENT '加限制的原因（必填）',
  added_by_type      VARCHAR(16)     NOT NULL COMMENT 'STAFF / SYSTEM',
  added_by_id        BIGINT UNSIGNED NULL,
  added_by_name      VARCHAR(100)    NULL,
  added_at_utc       DATETIME(3)     NOT NULL,
  released_by_type   VARCHAR(16)     NULL,
  released_by_id     BIGINT UNSIGNED NULL,
  released_by_name   VARCHAR(100)    NULL,
  released_at_utc    DATETIME(3)     NULL,
  release_reason     VARCHAR(500)    NULL COMMENT '解除原因（必填）',
  suspended_pairs    TEXT            NULL COMMENT '本限制挂起的审批：[approvalId:suspendId,...]，解除时逐个移除',
  active_key         VARCHAR(64)     GENERATED ALWAYS AS (IF(status = 'ACTIVE', CONCAT(customer_id, ':', type), NULL)) STORED
                     COMMENT '同一客户同一种限制只能有一条生效中',
  created_at         DATETIME(3)     NOT NULL,
  updated_at         DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_restriction_active (active_key),
  KEY idx_restriction_customer (customer_id, type, status, id),
  KEY idx_restriction_added (added_at_utc, id),
  CONSTRAINT fk_restriction_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='客户限制（17.5）';
