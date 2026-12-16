-- 第 2 批 B2-6：IB 推广码 / 推广链接 / 账号归属（说明书 10；AC-11、AC-36）。
-- ib_node、promo_link 在 V9 已有；这里补：可复用的推广码、账号归属段（换上级时留历史）、默认上级参数。

CREATE TABLE promo_code (
  code         VARCHAR(24)     NOT NULL COMMENT '推广码（大写，IB + 8 位十六进制，不可枚举）',
  ib_id        BIGINT UNSIGNED NOT NULL,
  group_name   VARCHAR(64)     NULL COMMENT '绑定账号类型；空 = 不限（开户时客户选组）',
  status       VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED',
  created_by   BIGINT UNSIGNED NULL,
  created_at   DATETIME(3)     NOT NULL,
  disabled_at  DATETIME(3)     NULL,
  PRIMARY KEY (code),
  KEY idx_promo_code_ib (ib_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'IB 推广码（可重复使用，区别于一次性的推广链接令牌）';

CREATE TABLE ib_account_owner (
  login      BIGINT UNSIGNED NOT NULL,
  ib_id      BIGINT UNSIGNED NOT NULL COMMENT '这个账号算谁的业绩（换上级时新起一段）',
  effective_from DATETIME(3)  NOT NULL,
  effective_to   DATETIME(3)  NULL COMMENT '空 = 当前',
  created_at DATETIME(3)      NOT NULL,
  PRIMARY KEY (login, effective_from),
  KEY idx_ib_account_owner_ib (ib_id, effective_to)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 账号的 IB 归属段（左闭右开）';

INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES
  ('IB_DEFAULT_PARENT', '', UTC_TIMESTAMP(3), NULL);
