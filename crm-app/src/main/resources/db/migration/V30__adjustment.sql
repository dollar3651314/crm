-- 第 4 批 B4-3：调账单（主钱包）与入金回调待财务。
-- 调账单本身仍是 fund_tx（type=ADJUSTMENT）；这里只放调账专属字段，钱仍只经 WalletOps。

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('ADJUSTMENT', '调账审批', 'Adjustment approval', 'ZJ-08', 1440, 0, 1);

ALTER TABLE fund_tx
  ADD COLUMN adj_direction   VARCHAR(8)    NULL COMMENT '调账方向：ADD / SUBTRACT',
  ADD COLUMN adj_source      VARCHAR(16)   NULL COMMENT '调账来源：NORMAL / CLAWBACK',
  ADD COLUMN recon_diff_id   BIGINT UNSIGNED NULL COMMENT '扣回类关联的对账差异',
  ADD COLUMN actual_amount   DECIMAL(18,2) NULL COMMENT '实际扣到 / 加到的金额（通过后写）',
  ADD COLUMN debt_amount     DECIMAL(18,2) NULL COMMENT '这次新记的欠款（扣回不够时）',
  ADD COLUMN initiated_by    BIGINT UNSIGNED NULL COMMENT '发起员工',
  ADD COLUMN reviewed_by     BIGINT UNSIGNED NULL COMMENT '审核员工',
  ADD COLUMN reviewed_at_utc DATETIME(3)   NULL,
  ADD KEY idx_fund_tx_recon_diff (recon_diff_id);

-- 差异跟着调账走：WAITING_ADJUSTMENT 不参加 30 分钟释放；调账执行时 DONE，驳回 / 撤回回 OPEN。
ALTER TABLE recon_diff
  ADD COLUMN adjustment_fund_tx_id BIGINT UNSIGNED NULL COMMENT '从这条差异发起的调账单（fund_tx.id）',
  ADD KEY idx_recon_diff_adjustment (adjustment_fund_tx_id);

-- 入金回调同事件号不同额：待财务领取；标不入账或从这条记录发起补差调账。
ALTER TABLE provider_callback
  ADD COLUMN finance_status VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT 'NONE / PENDING / CLAIMED / NOT_CREDITED / ADJUSTED',
  ADD COLUMN claimed_by BIGINT UNSIGNED NULL,
  ADD COLUMN claimed_at_utc DATETIME(3) NULL,
  ADD COLUMN handled_by BIGINT UNSIGNED NULL,
  ADD COLUMN handled_at_utc DATETIME(3) NULL,
  ADD COLUMN handle_note VARCHAR(500) NULL,
  ADD COLUMN adjustment_fund_tx_id BIGINT UNSIGNED NULL,
  ADD KEY idx_provider_callback_finance (handle_result, finance_status, id);
