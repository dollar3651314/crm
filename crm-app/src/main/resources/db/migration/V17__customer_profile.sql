-- 第 2 批 B2-5：客户档案（说明书 30 的 3.1～3.5；AC-12）。
-- 只加档案需要的表：标签、跟进、交接；客户主表、销售归属流水 V9 已有（sales_assignment_log）。
-- 数据范围用 V2 已有的 role.data_scope（ALL / TEAM / OWN）；团队功能未上线，TEAM 先按 OWN 处理，交付说明写明。

CREATE TABLE customer_tag (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  name       VARCHAR(32)     NOT NULL,
  created_at DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_customer_tag_name (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户标签（后台维护）';

CREATE TABLE customer_tag_link (
  customer_id BIGINT UNSIGNED NOT NULL,
  tag_id      BIGINT UNSIGNED NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  created_by  BIGINT UNSIGNED NULL,
  PRIMARY KEY (customer_id, tag_id),
  KEY idx_customer_tag_link_tag (tag_id, customer_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户 × 标签';

CREATE TABLE customer_follow_up (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  customer_id BIGINT UNSIGNED NOT NULL,
  staff_id    BIGINT UNSIGNED NULL COMMENT '写跟进的人；系统写为空',
  content     VARCHAR(2000)   NOT NULL,
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_customer_follow_up (customer_id, created_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '客户跟进记录（只追加）';

CREATE TABLE customer_handover (
  id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  from_staff   BIGINT UNSIGNED NOT NULL COMMENT '离职销售',
  to_staff     BIGINT UNSIGNED NOT NULL COMMENT '接手销售',
  customer_cnt INT UNSIGNED    NOT NULL,
  reason       VARCHAR(500)    NOT NULL,
  created_by   BIGINT UNSIGNED NULL,
  created_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_customer_handover (created_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '销售离职交接（一次一行，明细看 sales_assignment_log）';

INSERT INTO customer_tag (name, created_at) VALUES
  ('重点客户', UTC_TIMESTAMP(3)),
  ('待跟进', UTC_TIMESTAMP(3)),
  ('已认证', UTC_TIMESTAMP(3));
