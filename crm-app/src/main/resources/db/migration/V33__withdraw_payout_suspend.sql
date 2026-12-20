-- B4-6：待付款挂起（R-05-10、R-05-20；技术方案 5.5 续第 20～23 行）。
-- 挂起不改 fund_tx.status（仍是 WAIT_PAYMENT），"挂起中" = payout_suspend 有 removed_at_utc IS NULL 的原因。
CREATE TABLE payout_suspend (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  fund_tx_id     BIGINT UNSIGNED NOT NULL,
  reason         VARCHAR(16)     NOT NULL COMMENT 'RISK 风控 / REVERSAL 入金冲正 / DEBT 欠款',
  added_at_utc   DATETIME(3)     NOT NULL,
  removed_at_utc DATETIME(3)     NULL COMMENT '为空 = 还挂着；撤 = 写时间，不删行',
  PRIMARY KEY (id),
  KEY idx_payout_suspend_active (fund_tx_id, removed_at_utc),
  KEY idx_payout_suspend_reason (reason, removed_at_utc),
  CONSTRAINT fk_payout_suspend_fund_tx FOREIGN KEY (fund_tx_id) REFERENCES fund_tx (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '待付款出金的挂起原因（B4-6；原因全撤后同一单号自动再发）';

-- Q-D7：审批阶段的挂起原因也要能按代码撤；旧的自由文字照留。
ALTER TABLE approval_suspend
  ADD COLUMN code VARCHAR(16) NULL COMMENT 'RISK / REVERSAL / DEBT；员工手工挂起为 NULL' AFTER reason,
  ADD KEY idx_approval_suspend_code (approval_id, code, removed_at_utc);

-- 存量风控挂起回填，否则 B4-6 上线前挂起的单在解除限制时按 RISK 撤不到（开工回复第 5 条）。
UPDATE approval_suspend
   SET code = 'RISK'
 WHERE code IS NULL
   AND reason LIKE '限制出金：%';
