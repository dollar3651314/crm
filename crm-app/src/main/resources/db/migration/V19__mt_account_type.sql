-- 第 2 轮 🔴B：开户账号类型（说明书 R-03-05/06、31 XT-02）。
-- 客户只能选可见类型，杠杆只能选类型档位内的值；组由类型决定，客户不能自己填。
CREATE TABLE mt_account_type (
  code           VARCHAR(32)     NOT NULL COMMENT '类型码（门户可见，不用自增 id）',
  name_zh        VARCHAR(64)     NOT NULL,
  name_en        VARCHAR(64)     NOT NULL,
  mt_group       VARCHAR(64)     NOT NULL COMMENT '对应的 MT5 组',
  leverage_tiers VARCHAR(255)    NOT NULL COMMENT '可选杠杆，逗号分隔，如 100,200,500',
  visible        TINYINT(1)      NOT NULL DEFAULT 1 COMMENT '客户是否可见',
  sort           INT             NOT NULL DEFAULT 0,
  created_by     BIGINT UNSIGNED NULL,
  created_at     DATETIME(3)     NOT NULL,
  updated_by     BIGINT UNSIGNED NULL,
  updated_at     DATETIME(3)     NULL,
  PRIMARY KEY (code),
  KEY idx_mt_account_type_sort (visible, sort)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='MT5 开户账号类型';

ALTER TABLE mt_account ADD COLUMN account_type_code VARCHAR(32) NULL COMMENT '开户时选的账号类型' AFTER customer_id;

INSERT INTO mt_account_type (code, name_zh, name_en, mt_group, leverage_tiers, visible, sort, created_at) VALUES
 ('STANDARD', '标准账户', 'Standard', 'real\\standard', '100,200,500,1000,2000', 1, 10, UTC_TIMESTAMP(3)),
 ('PRO', '专业账户', 'Pro', 'real\\pro', '100,200,500', 1, 20, UTC_TIMESTAMP(3)),
 ('ECN', 'ECN 账户', 'ECN', 'real\\ecn', '100,200', 0, 30, UTC_TIMESTAMP(3));
