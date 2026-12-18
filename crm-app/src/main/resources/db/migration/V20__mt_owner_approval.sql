-- 第 2 轮 🔴F：MT5 账号归属变更走审批（IB-02 发起、IB-03 审批）。
CREATE TABLE ib_owner_request (
  id         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  login      BIGINT UNSIGNED NOT NULL,
  ib_id      BIGINT UNSIGNED NOT NULL,
  status     VARCHAR(16)     NOT NULL COMMENT 'PENDING / APPROVED / REJECTED / WITHDRAWN',
  reason     VARCHAR(500)    NULL,
  created_by BIGINT UNSIGNED NULL,
  created_at DATETIME(3)     NOT NULL,
  finished_at DATETIME(3)    NULL,
  PRIMARY KEY (id),
  KEY idx_ib_owner_request (login, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='账号归属变更申请（审批业务单）';

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
 ('MT_OWN', 'MT5 账号归属变更', 'MT5 account owner change', 'IB-03', 1440, 0, 1);
