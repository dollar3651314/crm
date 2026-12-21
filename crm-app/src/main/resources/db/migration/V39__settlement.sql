-- 第 5 批 B5-3 日结与佣金入账（任务书 -4 B5-3；技术方案 7.1 第 1～9 步；说明书 R-11-04～R-11-06、F13、T-8、T-10、S-Q36、S-Q39；通知 E-28、E-45）。
-- 迁移号：staging 最大 V36（#92），V37 契约 E 证明分支（#93，不合并）、V38 B5-2（#94，审查中）已占，本块取 V39。

-- 日结单：每个 IB 每个服务器日一张（唯一 (ib_id, server_day)，重跑撞键 = 已结过、跳过，R-11-06）。
-- 金额 = 这张单记下的明细（commission_item.settlement_id）合计；冻结时"已冻结"不动钱，解冻入账在 B5-8。
CREATE TABLE settlement (
  id                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  ib_id              BIGINT UNSIGNED NOT NULL,
  customer_id        BIGINT UNSIGNED NOT NULL COMMENT 'IB 本人的客户号（ib_node.customer_id，进哪个佣金钱包）',
  server_day         DATE            NOT NULL COMMENT '结的是哪个服务器日（明细的 settle_day）',
  status             VARCHAR(16)     NOT NULL COMMENT 'CREDITED 已入账（含 0.00）/ FROZEN 已冻结（B5-8 解冻后改已入账）',
  item_count         INT             NOT NULL COMMENT '明细条数',
  deal_count         INT             NOT NULL COMMENT '成交笔数',
  volume_raw         BIGINT          NOT NULL COMMENT '计佣量原值合计（1 手 = 10,000）',
  amount             DECIMAL(18,2)   NOT NULL,
  late_deal_count    INT             NOT NULL DEFAULT 0 COMMENT '其中迟到成交（成交在更早的服务器日、日结后才算到，7.1 第 8 步）的笔数',
  fund_tx_id         BIGINT UNSIGNED NULL COMMENT '"佣金入账"资金单；0.00 和已冻结为空',
  repaid             DECIMAL(18,2)   NOT NULL DEFAULT 0.00 COMMENT '入账时先还的佣金钱包欠款（S-Q39）',
  settled_at_utc     DATETIME(3)     NOT NULL COMMENT '日结时刻（MT5 时钟 UTC）',
  credited_at_utc    DATETIME(3)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_settlement_ib_day (ib_id, server_day),
  KEY idx_settlement_day (server_day, id),
  KEY idx_settlement_customer (customer_id, status)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '日结单';

-- 整天补拉（7.1 第 2 步）：拉回来的每个 deal 号，按主键去重（分页重试不重复记）；对账（7.3）和 AC-34-02 逐个 deal 号比对用
CREATE TABLE refill_seen (
  server_day DATE            NOT NULL,
  deal       BIGINT UNSIGNED NOT NULL,
  PRIMARY KEY (server_day, deal)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '整天补拉见到的成交';

-- 每天一行日结任务记录：整天补拉的完成标记（页数、条数、最后一页不满）、比对结果、日结完成（7.1 第 2、5 步；7.3 要用完成标记）
CREATE TABLE settle_run (
  server_day          DATE        NOT NULL,
  refill_deals        INT         NULL COMMENT '整天补拉拉回多少笔（含不计佣）',
  refill_pages        INT         NULL,
  refill_last_partial TINYINT(1)  NULL COMMENT '最后一页不满（= 拉完了）',
  refill_done_utc     DATETIME(3) NULL COMMENT '整天补拉完成标记',
  missing_deals       INT         NULL COMMENT '补拉比对：MT5 有、crm 补拉前没有的笔数',
  settled_ibs         INT         NULL,
  settled_amount      DECIMAL(18,2) NULL,
  late_deals          INT         NULL COMMENT '记进这天的迟到成交笔数（E-45）',
  done_utc            DATETIME(3) NULL COMMENT '日结完成（闸已改"已结"）',
  PRIMARY KEY (server_day)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '日结任务记录';

-- E-28 日结完成（客户邮件，进模板表、后台可改；正文后面固定加客户结尾）
INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES
  ('CUST_COMMISSION_SETTLED', 'zh', 1, '【crm】日结完成：{amount} USD', '你 {day}（服务器日）的佣金 {amount} USD 已结算进佣金钱包。', 'SYSTEM', NULL, UTC_TIMESTAMP(3)),
  ('CUST_COMMISSION_SETTLED', 'en', 1, 'Daily settlement completed: {amount} USD', 'Your commission of {amount} USD for {day} (server day) has been credited to your commission wallet.', 'SYSTEM', NULL, UTC_TIMESTAMP(3));

-- 日结每个 IB 一个事务按 (ib_id, settle_day, status) 改明细：可重复读下没有这条索引，UPDATE 会顺着 (ib_id, server_day) 把这个 IB 所有天的明细和间隙都锁上，
-- 挡住同时算到这个 IB 别的天的算佣事务（#95 审查第 4 条）
CREATE INDEX idx_commission_item_ib_settle ON commission_item (ib_id, settle_day, status);
