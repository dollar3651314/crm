-- #177 方向 B 的 B-0（Amos 2026-12-23 定 B；审查复核实测只加索引安全）：WithdrawalRepo#lockOpenByCustomer
-- "WHERE customer_id=? AND type='WITHDRAW' AND status IN ('PENDING','WAIT_PAYMENT') FOR UPDATE" 以前走 idx_fund_tx_customer (customer_id, id)，
-- 可重复读下把这位客户的全部资金单（已退回 / 已完成的出金单、划转单、入金单）都锁上，扣回监听器、导入加限制在锁钱包之后锁到"资金单"层的行，
-- 和改判、回调、日对账互等（#177 复审 E1～E5 纯 SQL 实测）。加 (customer_id, type, status, id) 后只锁这位客户未完成的出金单（和索引上的间隙），
-- 仍是一句 FOR UPDATE（不改成"普通读再按主键锁"：违反规则 15，也会漏挂刚回到待付款的单），只加 FORCE INDEX 指定走这个索引
-- （小表上优化器为了省 ORDER BY id 的排序会选 idx_fund_tx_customer，锁的范围不能交给统计信息）。
-- 在线执行（#181 审查 🟡5）：写明 INPLACE / 不锁表，做不到就直接报错、不悄悄退成锁表复制；执行前确认 fund_tx 上没有长事务（information_schema.innodb_trx）。
ALTER TABLE fund_tx ADD KEY idx_fund_tx_customer_type_status (customer_id, type, status, id), ALGORITHM=INPLACE, LOCK=NONE;
