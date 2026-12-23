package app.crm.recon.internal;

/**
 * 第 7 批 B7-5：一条对账差异刚标了已处理（调账执行、补单、核实后标已处理）。提交后由 {@link RestoreOrphanService#onSettled} 另开事务看：
 * 是孤儿差异、而且这个客户的孤儿差异全部已处理 → 系统撤"恢复后差异"限制和出金上的同名挂起原因（同 Q-D5 C 冲正原因的写法）。
 */
public record RestoreOrphanSettled(long diffId) {}
