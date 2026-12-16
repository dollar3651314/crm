-- 第 2 批 B2-2：MT5 同步（组、品种、账号快照）、变更记录、提醒（技术方案 04-2、04-3）。
-- 只建表 / 建索引 / 插种子，不改已合入的迁移（技术方案 13.2、check-migrations.mjs）。

CREATE TABLE mt_group (
  name             VARCHAR(64)  NOT NULL COMMENT '组名（MT5 原样）',
  currency         VARCHAR(8)   NULL COMMENT '组结算货币',
  margin_mode      VARCHAR(16)  NULL COMMENT '保证金模式（真实 MT5 才有，模拟器为空）',
  leverage_default INT          NULL COMMENT '组默认杠杆（真实 MT5 才有，模拟器为空）',
  raw_json         JSON         NULL COMMENT '网关返回原文，排查用',
  synced_at        DATETIME(3)  NOT NULL,
  PRIMARY KEY (name)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 组（每次同步覆盖）';

CREATE TABLE mt_symbol (
  symbol      VARCHAR(32)   NOT NULL,
  description VARCHAR(128)  NULL,
  path        VARCHAR(128)  NULL,
  digits      TINYINT       NULL,
  raw_json    JSON          NULL,
  synced_at   DATETIME(3)   NOT NULL,
  PRIMARY KEY (symbol)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 品种（每次同步覆盖）';

CREATE TABLE mt_account (
  login       BIGINT UNSIGNED NOT NULL COMMENT 'MT5 登录号',
  customer_id BIGINT UNSIGNED NULL COMMENT '归属客户；后台代客开户或对不上的为空',
  group_name  VARCHAR(64)     NULL,
  leverage    INT             NULL,
  balance     DECIMAL(18,2)   NOT NULL DEFAULT 0.00,
  credit      DECIMAL(18,2)   NOT NULL DEFAULT 0.00,
  status      VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE / DISABLED（MT5 侧禁用）',
  opened_at   DATETIME(3)     NULL COMMENT 'MT5 注册时间',
  synced_at   DATETIME(3)     NOT NULL,
  PRIMARY KEY (login),
  KEY idx_mt_account_customer (customer_id, login),
  KEY idx_mt_account_group (group_name, login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 账号快照（同步覆盖；不存密码）';

CREATE TABLE mt_sync_run (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  trigger_kind  VARCHAR(16)     NOT NULL COMMENT 'SCHEDULE 定时 / MANUAL 立即同步',
  started_at    DATETIME(3)     NOT NULL,
  finished_at   DATETIME(3)     NULL,
  accounts      INT UNSIGNED    NOT NULL DEFAULT 0,
  groups_count  INT UNSIGNED    NOT NULL DEFAULT 0,
  symbols_count INT UNSIGNED    NOT NULL DEFAULT 0,
  changes_count INT UNSIGNED    NOT NULL DEFAULT 0,
  result        VARCHAR(16)     NOT NULL COMMENT 'RUNNING / OK / FAILED',
  error         VARCHAR(500)    NULL,
  PRIMARY KEY (id),
  KEY idx_mt_sync_run_started (started_at, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '每次同步一行（立即同步后看得到结果，AC-08-02）';

CREATE TABLE mt_change (
  id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  kind         VARCHAR(16)     NOT NULL COMMENT 'ACCOUNT 账号 / BALANCE 余额 / CREDIT 信用 / GROUP 组 / LEVERAGE 杠杆',
  login        BIGINT UNSIGNED NULL,
  field        VARCHAR(32)     NOT NULL,
  before_value VARCHAR(200)    NULL,
  after_value  VARCHAR(200)    NULL,
  source       VARCHAR(8)      NOT NULL COMMENT 'CRM 本方操作 / MT5 外部改动',
  order_ref    VARCHAR(32)     NULL COMMENT '本方操作的单号（CRM# 备注或改杠杆单号）',
  severity     VARCHAR(8)      NOT NULL COMMENT 'HIGH 资金 / MEDIUM 非资金',
  alert_id     BIGINT UNSIGNED NULL,
  status       VARCHAR(16)     NOT NULL DEFAULT 'NEW' COMMENT 'NEW / ACK 已处理 / IGNORED',
  detected_at  DATETIME(3)     NOT NULL,
  handled_by   BIGINT UNSIGNED NULL,
  handled_at   DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_mt_change_detected (detected_at, id),
  KEY idx_mt_change_login (login, detected_at),
  KEY idx_mt_change_status (status, severity, detected_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 变更记录（本方 / 外部，AC-08-02）';

CREATE TABLE mt_alert (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  level      VARCHAR(8)      NOT NULL COMMENT 'HIGH 红 / MEDIUM 黄',
  category   VARCHAR(16)     NOT NULL COMMENT 'BALANCE / GROUP / LEVERAGE / ACCOUNT',
  title_zh   VARCHAR(200)    NOT NULL,
  title_en   VARCHAR(200)    NOT NULL,
  body_zh    VARCHAR(1000)   NOT NULL,
  body_en    VARCHAR(1000)   NOT NULL,
  status     VARCHAR(16)     NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN / ACK',
  merged_into BIGINT UNSIGNED NULL COMMENT '同类的黄提醒并到哪一条（1 小时内合并，AC-08-53）',
  created_at DATETIME(3)     NOT NULL,
  mailed_at  DATETIME(3)     NULL,
  ack_by     BIGINT UNSIGNED NULL,
  ack_at     DATETIME(3)     NULL,
  PRIMARY KEY (id),
  KEY idx_mt_alert_status (status, created_at),
  KEY idx_mt_alert_category (category, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 提醒（黄合并、红单条；超 24 小时未处理标红由查询算）';
