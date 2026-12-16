-- B3-3：TopUP 回调记录、首次入金/入金业绩事件（技术方案 5.7、5.8、3.13 perf_event）。
-- provider_callback 每次回调一行；真正入账的 fund_tx 占 provider + event_id，重复回调只写这里。
CREATE TABLE provider_callback (
  id              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  provider        VARCHAR(32)     NOT NULL DEFAULT 'TOPUP',
  event_id        VARCHAR(64)     NOT NULL,
  callback_type   VARCHAR(24)     NOT NULL COMMENT 'deposit / deposit.reversed / unknown',
  verify_result   VARCHAR(16)     NOT NULL COMMENT 'VALID / INVALID',
  handle_result   VARCHAR(24)     NOT NULL COMMENT 'ACCEPTED / DUPLICATE_SAME / DIFFERENT_AMOUNT / BAD_DATA / UNKNOWN_TYPE',
  fund_tx_id      BIGINT UNSIGNED NULL,
  customer_id     BIGINT UNSIGNED NULL,
  customer_ref    VARCHAR(64)     NULL COMMENT 'TopUP 里的客户号（customer_no），不暴露门户',
  chain           VARCHAR(16)     NULL,
  address         VARCHAR(128)    NULL,
  txid            VARCHAR(128)    NULL,
  amount_raw      VARCHAR(64)     NULL,
  fee_raw         VARCHAR(64)     NULL,
  paid_amount     DECIMAL(18,2)   NULL,
  raw_body        TEXT            NOT NULL,
  message         VARCHAR(500)    NULL,
  received_at_utc DATETIME(3)     NOT NULL,
  processed_at_utc DATETIME(3)    NULL,
  PRIMARY KEY (id),
  KEY idx_provider_callback_event (provider, event_id),
  KEY idx_provider_callback_customer (customer_id, id),
  KEY idx_provider_callback_result (handle_result, received_at_utc),
  CONSTRAINT fk_provider_callback_fund_tx FOREIGN KEY (fund_tx_id) REFERENCES fund_tx (id),
  CONSTRAINT fk_provider_callback_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='TopUP 回调处理记录（5.8）';

-- 业绩事件只增：首次入金、入金、冲正负事件都按 (event_type, source_id) 占唯一键。
CREATE TABLE perf_event (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  event_type    VARCHAR(24)     NOT NULL COMMENT 'DEPOSIT / FIRST_DEPOSIT / DEPOSIT_REVERSED / FIRST_DEPOSIT_REVERSED',
  source_id     VARCHAR(64)     NOT NULL COMMENT '入金单号等不可重复来源',
  customer_id   BIGINT UNSIGNED NOT NULL,
  sales_id      BIGINT UNSIGNED NULL,
  team_id       BIGINT UNSIGNED NULL,
  event_mt5_utc DATETIME(3)     NOT NULL,
  server_day    DATE            NOT NULL,
  amount        DECIMAL(18,2)   NOT NULL,
  volume_raw    VARCHAR(32)     NULL,
  created_at    DATETIME(3)     NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_perf_event_source (event_type, source_id),
  KEY idx_perf_event_customer_day (customer_id, server_day),
  KEY idx_perf_event_sales_day (sales_id, server_day),
  CONSTRAINT fk_perf_event_customer FOREIGN KEY (customer_id) REFERENCES customer (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='业绩事件（7.7，只增）';

CREATE TRIGGER perf_event_no_update BEFORE UPDATE ON perf_event FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'perf_event is append-only';

CREATE TRIGGER perf_event_no_delete BEFORE DELETE ON perf_event FOR EACH ROW
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'perf_event is append-only';
