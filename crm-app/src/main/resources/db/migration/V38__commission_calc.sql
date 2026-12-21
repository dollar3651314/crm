-- 第 5 批 B5-2 拉成交、算佣（任务书 -3 B5-2；技术方案 3.11、4.5、4.10、6.1、6.4、6.5、7.1 第 4 步）。
-- 迁移号：staging 最大 V35（B5-1）；V36 是 #92（B147）的时钟告警邮件模板，V37 被契约 E 证明分支（#93，不合并）用，正式实现取 V38，避免同一个库上撞号。

-- 成交副本：主键 = MT5 deal 号（同一笔拉到两次只入一次，F15）。只追加：原始列和入库时定下的列写一次，不改不删（3.11）。
-- 处理状态不放这张表（放 deal_calc），这样 deal_copy 能整张拦 UPDATE / DELETE：下面两个触发器是迁移检查的窄口子，
-- 经 Amos 12-21 同意、只限 deal_copy 这一张表（scripts/check-migrations.mjs DEAL_COPY_TRIGGERS，按表名 + 触发器名 + BEFORE UPDATE / DELETE 精确匹配）
CREATE TABLE deal_copy (
  deal               BIGINT UNSIGNED NOT NULL COMMENT 'MT5 deal 号',
  login              BIGINT UNSIGNED NOT NULL,
  position_id        BIGINT UNSIGNED NULL,
  symbol             VARCHAR(32)     NOT NULL DEFAULT '',
  action             INT             NOT NULL COMMENT '0 买 / 1 卖 / 2 起是余额类',
  entry              INT             NOT NULL COMMENT '0 IN / 1 OUT / 2 INOUT / 3 OUT_BY',
  volume_raw         BIGINT          NOT NULL COMMENT 'MT5 Volume 原值（1 手 = 10,000）',
  volume_closed_raw  BIGINT          NOT NULL COMMENT 'MT5 VolumeClosed 原值（INOUT 的平仓量，F5）',
  time_server        DATETIME        NOT NULL COMMENT 'MT5 墙上时间（Time 秒数）',
  time_utc           DATETIME        NOT NULL COMMENT '成交时刻 UTC（ServerTime 换算）',
  server_offset      TINYINT         NOT NULL COMMENT '成交时刻的服务器时区（小时）',
  server_day         DATE            NOT NULL COMMENT '成交时刻的服务器日（F13）',
  symbol_group       VARCHAR(128)    NOT NULL DEFAULT '' COMMENT '入库时按 mt_symbol.path 记下的产品组（3.11，之后挪文件夹不影响重跑）',
  seen_after_mt5_utc DATETIME        NOT NULL COMMENT '这一轮窗口终点（MT5 时钟 UTC）',
  raw_json           JSON            NOT NULL COMMENT 'MT5 回包原样',
  PRIMARY KEY (deal),
  KEY idx_deal_copy_day (server_day, login),
  KEY idx_deal_copy_login (login, time_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '成交副本（只追加，不改不删）';

CREATE TRIGGER deal_copy_no_update BEFORE UPDATE ON deal_copy FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'deal_copy is append-only';

CREATE TRIGGER deal_copy_no_delete BEFORE DELETE ON deal_copy FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'deal_copy is append-only';

-- 成交的处理状态（一笔一行，和 deal_copy 同一事务插入）：只有这一列会变。time_utc 抄一份，"按 (成交时刻, deal) 取待算"走索引不回 deal_copy
CREATE TABLE deal_calc (
  deal        BIGINT UNSIGNED NOT NULL COMMENT 'MT5 deal 号（= deal_copy.deal）',
  time_utc    DATETIME        NOT NULL COMMENT '= deal_copy.time_utc',
  calc_status VARCHAR(24)     NOT NULL COMMENT 'PENDING 待算 / CALCULATED 已算 / NOT_COUNTED 不计佣 / SKIPPED_NO_ACCOUNT / SKIPPED_INCOMPLETE',
  PRIMARY KEY (deal),
  KEY idx_deal_calc_status (calc_status, time_utc, deal)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '成交处理状态（拆出来让 deal_copy 只追加）';


-- 拉取游标（存 UTC，不存服务器时间，10.4）：一条流一行
CREATE TABLE pull_cursor (
  stream            VARCHAR(64) NOT NULL COMMENT '例如 DEAL（成交，组掩码见配置 crm.rebate.deal-group-mask）',
  pulled_to_mt5_utc DATETIME    NOT NULL COMMENT '上一轮窗口终点（MT5 时钟 UTC）',
  PRIMARY KEY (stream)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '拉成交的游标';

-- 任务租约（4.5）：一类任务一行；拿 / 放都是自动提交的单条 UPDATE，按数据库时钟判过期；放租约设 1970（研发做法 01 C106）
CREATE TABLE job_lease (
  kind            VARCHAR(32) NOT NULL COMMENT 'DEAL_CALC：定时拉取算佣和手动补拉共用',
  lease_owner     VARCHAR(64) NULL,
  lease_until_utc DATETIME(3) NOT NULL,
  PRIMARY KEY (kind)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '任务租约（一类任务同时只跑一个）';

INSERT INTO job_lease (kind, lease_owner, lease_until_utc) VALUES ('DEAL_CALC', NULL, '1970-01-01 00:00:01');

-- 佣金明细：一笔成交、一个人最多一条（6.5）
CREATE TABLE commission_item (
  id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  deal             BIGINT UNSIGNED NOT NULL,
  ib_id            BIGINT UNSIGNED NOT NULL,
  layer            INT             NOT NULL COMMENT '链上第几层（1 = 顶级）',
  login            BIGINT UNSIGNED NOT NULL,
  group_name       VARCHAR(64)     NOT NULL DEFAULT '',
  symbol_group     VARCHAR(128)    NOT NULL DEFAULT '',
  symbol           VARCHAR(32)     NOT NULL DEFAULT '',
  volume_raw       BIGINT          NOT NULL COMMENT '计佣量原值（INOUT 取 VolumeClosed，F5）',
  rate_per_lot     DECIMAL(18,2)   NOT NULL,
  amount           DECIMAL(18,2)   NOT NULL,
  plan_version_id  BIGINT UNSIGNED NULL,
  chain_version_id BIGINT UNSIGNED NULL COMMENT '链路额度版本；没有时为空（F7、F9）',
  reason           VARCHAR(16)     NULL COMMENT '空 / UNCONFIGURED 未配返佣',
  status           VARCHAR(16)     NOT NULL COMMENT 'PENDING 待结算',
  server_day       DATE            NOT NULL,
  settle_day       DATE            NOT NULL COMMENT '进哪天的日结单（写明细时按 day_gate 定，7.1 第 4 步）',
  time_utc         DATETIME(3)     NOT NULL COMMENT '成交时刻 UTC（列表按它翻页）',
  settlement_id    BIGINT UNSIGNED NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_commission_item (deal, ib_id),
  KEY idx_commission_item_ib_day (ib_id, server_day),
  KEY idx_commission_item_day (server_day, id),
  KEY idx_commission_item_time (time_utc, id),
  KEY idx_commission_item_login (login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '佣金明细';

-- 统计（3.17）：写明细的同一事务里累加
CREATE TABLE commission_agg_daily (
  server_day   DATE            NOT NULL,
  ib_id        BIGINT UNSIGNED NOT NULL,
  group_name   VARCHAR(64)     NOT NULL,
  symbol_group VARCHAR(128)    NOT NULL,
  deal_count   INT             NOT NULL,
  volume_raw   BIGINT          NOT NULL,
  amount       DECIMAL(18,2)   NOT NULL,
  PRIMARY KEY (server_day, ib_id, group_name, symbol_group)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '佣金按天 × IB × 组 × 产品组汇总';

-- 日闸（7.1）：算佣写明细先对当天这一行加共享锁读；日结关闸改状态（B5-3）
CREATE TABLE day_gate (
  server_day DATE        NOT NULL,
  status     VARCHAR(16) NOT NULL COMMENT 'OPEN 开放 / CLOSING 结算中 / CLOSED 已结',
  PRIMARY KEY (server_day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '日闸';

-- 组变更段（3.11；本块只回填第一段，新写入在 B5-5）
CREATE TABLE account_group_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  login                  BIGINT UNSIGNED NOT NULL,
  old_group              VARCHAR(64)     NULL,
  new_group              VARCHAR(64)     NOT NULL,
  effective_from_mt5_utc DATETIME        NULL COMMENT '空 = 第一段（不设起点，T-13）',
  effective_to_mt5_utc   DATETIME        NULL,
  discovered_at_utc      DATETIME        NULL,
  mt5_changed_at         DATETIME        NULL,
  PRIMARY KEY (id),
  KEY idx_account_group_log_login (login, effective_from_mt5_utc)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '交易账号组变更段（左闭右开）';

INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc)
  SELECT login, NULL, group_name, NULL, NULL FROM mt_account WHERE group_name IS NOT NULL AND group_name <> '';

-- 账号归属段（-10 Q3，Amos 12-20 定 A）：替代 ib_account_owner（V18）。旧表数据迁进来、旧表停写只读保留
CREATE TABLE account_attr_log (
  id                     BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  login                  BIGINT UNSIGNED NOT NULL,
  ib_id                  BIGINT UNSIGNED NULL COMMENT '上级 IB（ib_node.id）；空 = 没有上级',
  effective_from_mt5_utc DATETIME        NULL COMMENT '空 = 第一段（不设起点）',
  effective_to_mt5_utc   DATETIME        NULL COMMENT '空 = 当前',
  source                 VARCHAR(32)     NOT NULL COMMENT 'OPEN 开户 / OWNER_REQUEST 改归属单 / MIGRATED_V18',
  created_at             DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  KEY idx_account_attr_log_login (login, effective_from_mt5_utc),
  KEY idx_account_attr_log_ib (ib_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '交易账号归属段（左闭右开）';

INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at)
  SELECT login, ib_id, CASE WHEN rn = 1 THEN NULL ELSE effective_from END, effective_to, 'MIGRATED_V18', created_at
  FROM (SELECT login, ib_id, effective_from, effective_to, created_at, ROW_NUMBER() OVER (PARTITION BY login ORDER BY effective_from) AS rn
        FROM ib_account_owner) o;
-- 旧表停写：没有代码再写它（TableOwnershipTest 去掉了 tradeacct -> ib_account_owner 的例外）；INSERT 触发器不在迁移白名单里，没加
