package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.funds.api.WithdrawalPayoutOps;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * crm-nameless-withdraw#1：门户注册不收姓名、KYC 通过也不回写，自己注册的客户没有姓名。出金提交、待付款挂起中客户撤回的审计经办人
 * （audit_log.actor_name 非空）和审批发起人（approval.initiator_name 非空）以前直接用 {@code customer.name()} → null → 500。
 * 现在按 {@code Customers.Customer#auditName}：姓名空白用客户号。门户这一层（HTTP 2xx）见 {@code PortalNamelessWithdrawTest}。
 */
class WithdrawalNamelessContractTest extends WithdrawalSuspendContractSupport {

  @Test
  @DisplayName("没有姓名的客户：提交出金成功（审批发起人、审计经办人是客户号）；待付款挂起中客户撤回成功、冻结回 0（撤回的审计经办人也是客户号）")
  void namelessSubmitAndWithdrawSuspended() {
    long c = customer("1000.00");
    jdbc.update("UPDATE customer SET name = NULL WHERE id = ?", c);
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);

    WithdrawalPayoutOps.View v = suspendedWaiting(c, "100.00", app.crm.funds.api.WithdrawalSuspendOps.RISK);
    assertThat(jdbc.queryForObject("SELECT initiator_name FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", String.class, String.valueOf(v.id())))
        .as("审批发起人：客户号").isEqualTo(no);
    assertWallet(c, "1000.00", "100.00", "0.00");

    WithdrawalPayoutOps.View after = suspend.withdrawByCustomer(c, v.id(), IP);
    assertThat(after.status()).as("撤回成功").isEqualTo(WITHDRAWN);
    assertWallet(c, "1000.00", "0.00", "0.00");
    List<String> actors = jdbc.queryForList("SELECT DISTINCT actor_name FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ?", String.class, c);
    assertThat(actors).as("这位客户的审计经办人（提交、撤回）都是客户号").containsExactly(no);
  }
}
