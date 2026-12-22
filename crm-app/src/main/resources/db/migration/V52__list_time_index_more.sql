-- 第 6 批 B6-9b 列表默认近 30 天（说明书 35 LB-2、AC-35-06）L3 起各列表按时间段查要走的索引（迁移号 V52 由主会话分给 B6-9b，全放这一个文件）。
-- L3 对账差异：差异列表按发现时间段查、按发现时刻 + id 倒序翻页。
-- 原来只有 (status, found_at_utc)，看全部的人（不带状态）EXPLAIN 是全表扫描 + 排序。
-- EXPLAIN 实测（测试库 104 行，2026-12-21）：时间段选得出少数行时走这个索引（range，Backward index scan，没有 filesort）；
-- 时间段盖住一半以上的行时优化器仍选全表扫描（数据少）；带名下范围先走 customer 的 idx_customer_sales。
ALTER TABLE recon_diff ADD KEY idx_recon_diff_found (found_at_utc, id);

-- L4 审批中心：按提交时间段查（a.created_at，UTC）。原来没有 created_at 的索引，EXPLAIN 是全表扫描。
-- EXPLAIN 实测（测试库 767 张，2026-12-22）：时间段选得出少数单时走它（range）；近 30 天盖住 7 成以上的单（测试数据都在 12-09）时优化器选全表扫描；
-- 排序是"未结束按截止、已结束按结束时刻"的表达式，总要 filesort（最多 500 张）。
ALTER TABLE approval ADD KEY idx_approval_created (created_at);
