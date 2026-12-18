package app.crm.customer.api;

/**
 * 注册时客户号连撞 {@code CustomerRepo.MAX_ATTEMPTS} 次（每次撞号的概率约 10⁻⁹，正常不会发生）。
 * <b>故意不是</b> {@code DuplicateKeyException}：注册流程把 DuplicateKeyException 翻成 409 EMAIL_TAKEN，
 * 撞号用完不能被当成"邮箱已注册"，要落到兜底回 500（日志关键字 {@code CUSTOMER_NO_EXHAUSTED}）。
 */
public class CustomerNoExhaustedException extends IllegalStateException {
  public CustomerNoExhaustedException(int attempts) {
    super("CUSTOMER_NO_EXHAUSTED：客户号连撞 " + attempts + " 次");
  }
}
