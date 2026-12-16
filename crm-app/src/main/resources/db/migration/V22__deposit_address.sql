-- B3-1：入金地址（技术方案 3.10 deposit_address、5.7）。
-- 每个客户每条链一个固定地址；地址由 TopUP 生成，crm 只存不改。
CREATE TABLE deposit_address (
  customer_id BIGINT UNSIGNED NOT NULL,
  chain       VARCHAR(16)     NOT NULL COMMENT 'TRC20 / ERC20 / BSC',
  address     VARCHAR(128)    NOT NULL,
  provider    VARCHAR(32)     NOT NULL DEFAULT 'TOPUP',
  created_at  DATETIME(3)     NOT NULL,
  PRIMARY KEY (customer_id, chain),
  UNIQUE KEY uk_deposit_address_chain_addr (chain, address),
  KEY idx_deposit_address_addr (address)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='客户入金地址（永久）';
