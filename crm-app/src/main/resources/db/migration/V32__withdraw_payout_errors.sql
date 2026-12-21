-- B4-5：出金付款异常（说明书 R-05-11～14，技术方案 5.5 第 39～41 行）。
-- status 新增 WAIT_PAYMENT（待付款）、REFUNDED（已退回钱包）；payout_state 记 TopUP 最近确认状态，
-- manual_check_result 只在 TG-1 未上线、超 24 小时人工退回时填写（R-05-14/F1）。
ALTER TABLE fund_tx
  ADD COLUMN payout_state VARCHAR(24) NULL COMMENT 'TopUP 最近状态：WAIT_PAYMENT/REVIEWING/REJECTED/FAILED/CLOSED/UNKNOWN/MISMATCH/REJECTED_UNCONFIRMED' AFTER payout_attempt,
  ADD COLUMN payout_mismatch TINYINT(1) NOT NULL DEFAULT 0 COMMENT '409 查回金额/地址/链对不上，禁止退回' AFTER payout_state,
  ADD COLUMN manual_check_result VARCHAR(500) NULL COMMENT 'TG-1 未上线时人工核对 TopUP 后台的结果' AFTER payout_mismatch,
  ADD COLUMN refunded_at_utc DATETIME(3) NULL AFTER manual_check_result,
  ADD COLUMN refunded_by BIGINT UNSIGNED NULL AFTER refunded_at_utc;
