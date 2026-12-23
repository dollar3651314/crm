-- #183 审查 🟡4（crm-b1-review#1）：ApprovalRepo#lockForUpdate(type, refId)
-- "WHERE type=? AND ref_id=? ORDER BY id LIMIT 1 FOR UPDATE" 没有 (type, ref_id) 索引，走 PRIMARY 全索引扫描，可重复读下把扫过的审批单都锁上
-- （审查实测：按 (WITHDRAW, 某出金单) 锁到单号更小的别的类型审批单，另一事务 FOR UPDATE NOWAIT 被挡 3572；按客户挂起 / 撤挂起时不同客户的审批互相排队）。
-- 加 (type, ref_id, id) 后只锁这一张（和索引上的间隙）；查询加 FORCE INDEX 指定走它（小表上优化器为了省 ORDER BY id 会选 PRIMARY）。
-- 在线执行：MySQL 8 加二级索引默认 INPLACE、不锁表（迁移检查只许 ADD 子句，不写 ALGORITHM / LOCK）；上线前确认 approval 上没有长事务（information_schema.innodb_trx）。
ALTER TABLE approval ADD KEY idx_approval_type_ref (type, ref_id, id);
