-- 第 6 批 B6-9 列表默认近 30 天（说明书 35 LB-2、AC-35-06）：列表按时间段查要走索引。
-- 资金流水（划转、出金、调账）按 type + created_at 筛、按 created_at、id 倒序翻页；原来只有 (type, status, id)。
-- EXPLAIN 实测（测试库）：不带名下范围走这个索引；带名下范围优化器先走 customer 的 idx_customer_sales，复合索引另记待统一修复。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_type_created (type, created_at, id);
