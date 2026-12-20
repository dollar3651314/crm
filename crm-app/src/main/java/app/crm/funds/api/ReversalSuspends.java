package app.crm.funds.api;

/** 入金冲正已提交：在提交后另开事务把客户待审批/待付款出金挂起（B4-6，Q-D5）。 */
public record ReversalSuspends(long customerId) {}
