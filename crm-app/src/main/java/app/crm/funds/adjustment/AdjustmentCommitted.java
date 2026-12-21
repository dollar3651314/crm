package app.crm.funds.adjustment;

/** 调账已提交（尤其扣回）：提交后再查冲正差异，全部处理完才撤出金挂起。 */
public record AdjustmentCommitted(long customerId) {}
