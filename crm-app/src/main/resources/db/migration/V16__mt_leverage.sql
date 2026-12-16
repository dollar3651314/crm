-- 第 2 批 B2-4：改杠杆（说明书 15 的 AC-15；技术方案 05-2 的审批类型）。
-- 超档位要审批（SP-03）；审批中不能再次提交（AC-16-03）；结果不明人工核对（SP-09）。

CREATE TABLE mt_leverage_order (
  id            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  order_no      VARCHAR(24)     NOT NULL COMMENT 'LEV-服务器日-序号',
  customer_id   BIGINT UNSIGNED NOT NULL,
  login         BIGINT UNSIGNED NOT NULL,
  from_leverage INT             NOT NULL,
  to_leverage   INT             NOT NULL,
  status        VARCHAR(24)     NOT NULL COMMENT 'PENDING 待审 / APPROVED 已通过待发送 / SENDING / DONE / REFUSED / UNKNOWN / MANUAL 待人工 / REJECTED / WITHDRAWN',
  reason        VARCHAR(500)    NULL COMMENT '客户填的用途（可选）',
  retcode       VARCHAR(16)     NULL,
  error_code    VARCHAR(64)     NULL,
  created_at    DATETIME(3)     NOT NULL,
  approved_at   DATETIME(3)     NULL,
  sent_at       DATETIME(3)     NULL,
  checked_at    DATETIME(3)     NULL COMMENT '不明状态最后一次按账号查询的时刻（恢复扫描每 5 分钟查一次）',
  finished_at   DATETIME(3)     NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_mt_leverage_order_no (order_no),
  KEY idx_mt_leverage_customer (customer_id, id),
  KEY idx_mt_leverage_login (login, status),
  KEY idx_mt_leverage_status (status, sent_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = 'MT5 改杠杆单';

INSERT INTO approval_type (type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled) VALUES
  ('MT_LEV', 'MT5 改杠杆', 'MT5 leverage change', 'SP-03', 1440, 0, 1);
