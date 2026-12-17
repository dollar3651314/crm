-- B3-4：对账差异（技术方案 7.3 / 7.4 / 5.8；说明书 13 的 recon_diff）。唯一 (server_day, party, diff_type, ref_no)，重跑只更新不新增。
CREATE TABLE recon_diff (
  id               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  server_day       DATE            NOT NULL COMMENT '归属服务器日：缺单 = 到账时刻的服务器日；冲正 = 原入金单的服务器日',
  party            VARCHAR(16)     NOT NULL COMMENT 'TOPUP / MT5',
  diff_type        VARCHAR(32)     NOT NULL COMMENT 'TOPUP_MISSING / TOPUP_REVERSED …',
  ref_no           VARCHAR(128)    NOT NULL COMMENT '关联号：事件号 / 入金单号 / deal 号',
  customer_id      BIGINT UNSIGNED NULL,
  fund_tx_id       BIGINT UNSIGNED NULL,
  crm_amount       DECIMAL(18,2)   NULL,
  party_amount     DECIMAL(18,2)   NULL,
  party_amount_raw VARCHAR(64)     NULL,
  detail           VARCHAR(500)    NULL,
  status           VARCHAR(24)     NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN（待处理）；处理流转在第 4、6 批',
  found_at_utc     DATETIME(3)     NOT NULL,
  last_seen_at_utc DATETIME(3)     NOT NULL,
  seen_count       INT UNSIGNED    NOT NULL DEFAULT 1,
  PRIMARY KEY (id),
  UNIQUE KEY uk_recon_diff (server_day, party, diff_type, ref_no),
  KEY idx_recon_diff_status (status, found_at_utc),
  KEY idx_recon_diff_customer (customer_id, id),
  CONSTRAINT fk_recon_diff_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
  CONSTRAINT fk_recon_diff_fund_tx FOREIGN KEY (fund_tx_id) REFERENCES fund_tx (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='对账差异（7.3，重跑只更新不新增）';
