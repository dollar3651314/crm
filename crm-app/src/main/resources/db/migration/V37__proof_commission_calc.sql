-- 契约 E 证明用（不合并，分支 claude/dev-crm-b5-contract-e）：只为让契约 E 的测试在 CI 上真跑一遍的最小表，B5-2 外包照任务书 -3 自己建、迁移号开工时另给。
CREATE TABLE deal_copy (
  deal              BIGINT UNSIGNED NOT NULL COMMENT 'MT5 deal 号',
  login             BIGINT UNSIGNED NOT NULL,
  time_utc          DATETIME        NOT NULL COMMENT '成交时刻 UTC（MT5 墙上时间秒数经 ServerTime 换）',
  action            INT             NOT NULL,
  entry             INT             NOT NULL,
  symbol            VARCHAR(32)     NOT NULL,
  symbol_group      VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '入库时按 mt_symbol.path 记下的产品组',
  volume_raw        BIGINT          NOT NULL,
  volume_closed_raw BIGINT          NOT NULL,
  calc_status       VARCHAR(24)     NOT NULL COMMENT 'PENDING / CALCULATED / NOT_COUNTED / SKIPPED_NO_ACCOUNT / SKIPPED_INCOMPLETE',
  PRIMARY KEY (deal),
  KEY idx_deal_copy_status (calc_status, time_utc, deal)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '成交副本（契约 E 证明用的最小版）';

CREATE TABLE commission_item (
  id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  deal             BIGINT UNSIGNED NOT NULL,
  ib_id            BIGINT UNSIGNED NOT NULL,
  login            BIGINT UNSIGNED NOT NULL,
  chain_version_id BIGINT UNSIGNED NULL,
  amount           DECIMAL(18,2)   NOT NULL,
  status           VARCHAR(16)     NOT NULL,
  server_day       DATE            NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_commission_item (deal, ib_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '佣金明细（契约 E 证明用的最小版）';

CREATE TABLE pull_cursor (
  id         TINYINT UNSIGNED NOT NULL,
  cursor_utc DATETIME         NOT NULL,
  PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '拉取游标（契约 E 证明用的最小版）';

CREATE TABLE calc_lease (
  id              TINYINT UNSIGNED NOT NULL,
  lease_owner     VARCHAR(64)      NULL,
  lease_until_utc DATETIME(3)      NOT NULL,
  PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '拉取 / 算佣租约（契约 E 证明用的最小版）';

INSERT INTO calc_lease (id, lease_owner, lease_until_utc) VALUES (1, NULL, '1970-01-01 00:00:01');

CREATE TABLE account_attr_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  login                  BIGINT UNSIGNED NOT NULL,
  ib_id                  BIGINT UNSIGNED NULL COMMENT '上级 IB；空 = 没有上级',
  effective_from_mt5_utc DATETIME        NULL COMMENT '空 = 第一段',
  effective_to_mt5_utc   DATETIME        NULL,
  PRIMARY KEY (id),
  KEY idx_account_attr_log_login (login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '账号归属段（契约 E 证明用的最小版）';

CREATE TABLE account_group_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  login                  BIGINT UNSIGNED NOT NULL,
  group_name             VARCHAR(64)     NOT NULL,
  effective_from_mt5_utc DATETIME        NULL COMMENT '空 = 第一段',
  effective_to_mt5_utc   DATETIME        NULL,
  PRIMARY KEY (id),
  KEY idx_account_group_log_login (login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '组变更段（契约 E 证明用的最小版）';
