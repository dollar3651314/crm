-- crm-async-dispatch#3（#276 复审 🟡4，主会话 12-31 定"机器检查或专门列二选一"，选专门列）：出金"转成付款中多久了"改认专门的列，不再认 updated_at。
-- updated_at 谁改一下都会变（恢复转换、调账、以后新加的 UPDATE），补发、抢占、发前核对都靠它判断"不超过 23 小时"，
-- 哪天有人在付款中、没付款编号的单上写了 updated_at，超过 24 小时的单就会被当成新的重发（同一个 Idempotency-Key 已出 TopUP 防重期，可能付两次）。
-- paying_since_utc 只在资金单从别的状态进付款中时写（FundTxServiceImpl.transition），别处的 UPDATE 改不到它。
-- 存量付款中的单用 updated_at 补（和改之前的口径一样）；以后某条路径进付款中却没写这一列（为空），补发、抢占都不认，直接转付款状态不明等人工（往安全的方向错）。
-- 迁移号：staging 最大号 + 1（V74 是 #276 的 dispatch_at_utc）。
ALTER TABLE fund_tx ADD COLUMN paying_since_utc DATETIME(3) NULL COMMENT '出金最近一次进付款中的时刻（UTC）：补发只认 23 小时以内的（crm-async-dispatch#3）' AFTER dispatch_at_utc;
UPDATE fund_tx SET paying_since_utc = updated_at WHERE type = 'WITHDRAW' AND status = 'PAYING';
