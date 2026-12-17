-- B3-5：钱包↔MT5 划转的状态不明时间（技术方案 5.4；状态不明满 30 分钟转待人工）。
-- 只加一列，不建新表；未知状态从第一次进入 UNKNOWN 起算，后续查询不覆盖。
ALTER TABLE fund_tx
  ADD COLUMN unknown_at_utc DATETIME(3) NULL COMMENT '第一次进入状态不明的 UTC 时刻（B3-5）' AFTER sent_at_utc;
