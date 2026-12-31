-- crm-a-batch#2（遗留资金 A 第 3 条 ③，第 6 批 B6-2 自查）：日对账按 updated_at 扫 D 日完成的划转单（Mt5ReconService：type IN 三种划转、status='DONE'、
-- updated_at 落在 D 日）、日报扫 D 日完成的出金（DailyReportService：type='WITHDRAW'、status='DONE'、updated_at 落在 D 日），
-- 以前只有 idx_fund_tx_type_status (type, status, id)，同类同状态的单越积越多就要整段回表比 updated_at。加 (type, status, updated_at, id)，按区间直接定位。
-- 只读查询用；加锁读都钉了索引或按主键（scripts/check-lock-index.mjs 核对）。迁移号：staging 最大号 + 1（V75 是 #284 的 paying_since_utc）。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_type_status_updated (type, status, updated_at, id);
