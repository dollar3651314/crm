-- 契约 H 证明分支（不合并）：在审登记，一行一个 IB / 链 / 方案；释放只改状态不删行。
CREATE TABLE review_scope (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_type  VARCHAR(32)     NOT NULL,
  order_no    VARCHAR(64)     NOT NULL,
  kind        VARCHAR(24)     NOT NULL,
  dim         CHAR(5)         NOT NULL COMMENT 'IB / CHAIN / PLAN',
  ref_id      BIGINT UNSIGNED NOT NULL,
  status      VARCHAR(10)     NOT NULL COMMENT 'ACTIVE / RELEASED',
  created_at  DATETIME(3)     NOT NULL,
  released_at DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_review_scope_ref (dim, ref_id, status),
  KEY idx_review_scope_order (order_type, order_no, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '在审互斥登记（契约 H 证明）';
