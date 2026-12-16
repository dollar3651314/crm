-- 第 2 批 B2-3：MT5 开户（说明书 03；技术方案 04-3）。
-- 三态：成功（DONE） / 明确拒绝（REFUSED） / 状态不明（UNKNOWN）；不明只查不重发。
-- 登录号池 V11 已有；这里只加开户单和系统参数（暂停开户开关）。

CREATE TABLE sys_param (
  param_key   VARCHAR(64)      NOT NULL,
  param_value VARCHAR(200)     NOT NULL,
  updated_at  DATETIME(3)      NOT NULL,
  updated_by  BIGINT UNSIGNED  NULL,
  PRIMARY KEY (param_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '系统参数（暂停开户等开关，B2-7b 设置页用）';

CREATE TABLE mt_open_order (
  id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_no    VARCHAR(24)     NOT NULL COMMENT '开户单号 OPN-服务器日-序号',
  customer_id BIGINT UNSIGNED NOT NULL,
  group_name  VARCHAR(64)     NOT NULL COMMENT '开户组（账号类型）',
  account_type_code VARCHAR(32) NULL COMMENT '开户时选的账号类型（V19 的类型码）',
  leverage    INT             NOT NULL,
  status      VARCHAR(24)     NOT NULL COMMENT 'SENDING 发送中 / DONE 已开户 / REFUSED 明确拒绝 / UNKNOWN 状态不明 / MANUAL 待人工',
  login       BIGINT UNSIGNED NULL COMMENT 'MT5 登录号（预留即写，失败作废）',
  retcode     VARCHAR(16)     NULL,
  error_code  VARCHAR(64)     NULL COMMENT '失败 / 不明的分类，给后台看',
  created_at  DATETIME(3)     NOT NULL,
  sent_at     DATETIME(3)     NULL COMMENT '已发给 MT5 的时刻（发之前先提交，技术方案 4.3）',
  checked_at  DATETIME(3)     NULL COMMENT '不明状态最后一次查询的时刻',
  finished_at DATETIME(3)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_mt_open_order_no (order_no),
  KEY idx_mt_open_customer (customer_id, id),
  KEY idx_mt_open_status (status, sent_at),
  KEY idx_mt_open_login (login)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 开户单（一个客户可以开多个账号）';

INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES
  ('MT_OPEN_PAUSED', '0', UTC_TIMESTAMP(3), NULL);
