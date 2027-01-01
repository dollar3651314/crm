-- 依赖：排在 V78（#333）、V79（#338）、V80（记设备 crm-batch-b1-portal）之后；开 PR 时按 staging 最大号 +1 再核一遍。本文件只建新表、插一行审批类型，不改别的表。
-- 资金第 4 条（Amos 01-01 定）：入金（钱包 → MT5 划转）在 MT5 同单号有多笔时，财务选其中一笔记完成，另一位复核通过才生效；
-- 其余几笔转成对账差异（MT5_DUP_DEAL）继续人工处理，不自动退款。一张资金单同时只能有一个待复核的选择（pending_key 唯一，复核结束置空）。
CREATE TABLE transfer_dup_pick (
  id             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  fund_tx_id     BIGINT UNSIGNED NOT NULL COMMENT '划转资金单（钱包 → MT5 / MT5 → 钱包，待人工、原因是"MT5 同单号多笔"）',
  ticket         VARCHAR(32)     NOT NULL COMMENT '财务选中的 MT5 成交号（deal）',
  others_json    JSON            NOT NULL COMMENT '选的时候 MT5 上同单号的其余几笔：[{"ticket":…,"profit":…}]，通过时逐笔记对账差异',
  reason         VARCHAR(500)    NOT NULL,
  approval_no    VARCHAR(32)     NOT NULL,
  status         VARCHAR(16)     NOT NULL COMMENT 'PENDING（待复核）/ APPROVED / REJECTED / WITHDRAWN',
  pending_key    BIGINT UNSIGNED NULL COMMENT '待复核时 = fund_tx_id，结束后为空：同一张资金单同时只有一个待复核的选择',
  picked_by      BIGINT UNSIGNED NOT NULL,
  picked_by_name VARCHAR(64)     NOT NULL,
  created_at     DATETIME(3)     NOT NULL,
  decided_by     BIGINT UNSIGNED NULL,
  decided_at     DATETIME(3)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_transfer_dup_pick_pending (pending_key),
  KEY idx_transfer_dup_pick_fund (fund_tx_id, id),
  CONSTRAINT fk_transfer_dup_pick_fund_tx FOREIGN KEY (fund_tx_id) REFERENCES fund_tx (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='MT5 同单号多笔：财务选一笔记完成（待复核 / 已通过 / 驳回 / 撤回）';

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('DUP_DEAL_PICK', 'MT5 同单号多笔选一笔记完成', 'Pick one of duplicate MT5 deals', 'ZJ-04', 1440, 0, 1);
