-- 在审登记的闸门行（crm-review-scope-deadlock#1，#145 裁决 a）。迁移号 V62（staging 最大 V61；主会话 12-23 定本 PR 先占 V62，#181 改用 V62；Flyway 没开 outOfOrder，迁移号先合先占）。
--
-- review_scope 只有普通索引，可重复读下按索引加锁读会连带锁住"间隙"，别的事务往这段间隙插行（登记、释放时改 status 也算插新的索引项）就要等。
-- 两种真死锁（本机 performance_schema / innodb_print_all_deadlocks 抓到）：
--   ① 发起：两张单在两棵树、共用一个方案，各自 FOR SHARE 查冲突（拿到同一段 plan_id 间隙的共享锁）再插登记行，互相等插入意向锁；
--   ② 复核：L 锁自己的登记行（FOR UPDATE，连带锁住它前面那段间隙）后去等方案行，W 拿着方案行、通过时释放登记行要往这段间隙插 RELEASED 索引项。
-- 改法：进"在审登记"这一层先按主键锁这一行（FOR UPDATE，主键等值命中已有行只锁这一行、不锁间隙），持到事务结束；
-- 发起登记、复核锁登记、IB 申请通过前的 probe、释放都先过它，碰 review_scope 的事务就排成一队，间隙锁不再交叉。
CREATE TABLE review_scope_gate (
  id   TINYINT UNSIGNED NOT NULL COMMENT '只有一行：1',
  note VARCHAR(64)      NOT NULL,
  PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin COMMENT = '在审登记闸门行（碰 review_scope 的事务先锁它排队）';

INSERT INTO review_scope_gate (id, note) VALUES (1, 'review_scope 闸门');
