-- B3-6：账号互转（父单 + 两段子单）在 fund_tx 上记转入账号和段号。
-- 只加两列，不建新表；两列都可空，fund_tx 其它类型和编号泄露契约直接插的互转单不带这两列也能写。
ALTER TABLE fund_tx
  ADD COLUMN to_login BIGINT UNSIGNED NULL COMMENT '互转父单 / 子单的转入账号 B（B3-6）' AFTER login,
  ADD COLUMN leg TINYINT NULL COMMENT '互转子单段号：1 = A → 钱包，2 = 钱包 → B（B3-6）' AFTER parent_tx_id;
