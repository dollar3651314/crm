package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.Wallets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-scope-fix#2（#279 审查 🟡4）：员工手写的原因里不管怎么写钱包地址，后台显示出来都是前 6 后 4（35 LB-11），全站一个打码函数
 * {@code common.text.WalletMask}：调账（列表、详情）、风控限制（加限制的回包、列表）、出金详情、审计页。写法各一种（大写 0X、不带 0x、夹空格、全角 Ｔ），
 * 各种写法的细节在 {@code WalletMaskTest}。
 */
@ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class ReasonMaskTest extends ApprovalTestSupport {
  static final String FULL_EVM = "52908400098527886E0F7030069857D2E4169EE7";
  static final String FULL_TRON = "vd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";

  @Autowired Customers customers;
  @Autowired Wallets wallets;

  long newCustomer() {
    String email = "rmask-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    customers.markEmailVerified(id, LocalDateTime.of(2026, 12, 1, 3, 0));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    return id;
  }

  String noOf(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  static void masked(String shown) {
    assertThat(shown).doesNotContain(FULL_EVM).doesNotContain(FULL_TRON).doesNotContain("8527886E0F7030069857D2").doesNotContain("MQiVtGxUa8hzkc1kY3");
  }

  @Test
  @DisplayName("调账原因（大写 0X）：调账列表、调账详情、审批中心详情的摘要都打码")
  void 调账() throws Exception {
    Who sa = who("sa", "打码超管");
    long c = newCustomer();
    long adj = body(post("/api/admin/funds/adjustments", sa, Map.of("customerNo", noOf(c), "walletKind", "MAIN", "direction", "ADD", "amount",
        new BigDecimal("10.00"), "source", "NORMAL", "reason", "客户说打到 0X" + FULL_EVM + " 了")).andExpect(status().isOk())).get("id").asLong();
    String detail = getOk("/api/admin/funds/adjustments/" + adj, sa).toString();
    assertThat(detail).contains("0X5290…9EE7");
    masked(detail);
    String list = getOk("/api/admin/funds/adjustments?span=all", sa).toString();
    assertThat(list).contains("0X5290…9EE7");
    masked(list);
    // 调账审批单的摘要带着原因：审批中心详情、列表也打码
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(adj));
    String apr = getOk("/api/admin/approvals/" + aid, sa).toString();
    assertThat(apr).contains("0X5290…9EE7");
    masked(apr);
  }

  @Test
  @DisplayName("风控限制原因（不带 0x、夹空格）：加限制的回包、限制列表、审计页都打码")
  void 风控和审计() throws Exception {
    Who sa = who("sa", "打码超管");
    long c = newCustomer();
    String reason = "钱包 5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7 疑似盗号";
    JsonNode added = body(post("/api/admin/risk/restrictions", sa, Map.of("customerNo", noOf(c), "type", "WITHDRAWAL", "reason", reason, "confirm", true))
        .andExpect(status().isOk()));
    masked(added.toString().replace(" ", ""));
    assertThat(added.toString()).contains("529084…9EE7");
    String list = getOk("/api/admin/risk/restrictions?span=all", sa).toString();
    assertThat(list).contains("529084…9EE7");
    masked(list.replace(" ", ""));
    // 审计页：加限制那条审计的原因（超管看全部；页面按对象号筛）
    String audit = getOk("/api/admin/audit?span=all&objectType=restriction&objectId=" + added.get("id").asLong(), sa).toString();
    assertThat(audit).contains("529084…9EE7");
    masked(audit.replace(" ", ""));
  }

  @Test
  @DisplayName("出金详情的原因（全角 Ｔ 开头的 TRON 地址）：打码；地址那一栏照旧按 KH-06 给（这里只核原因）")
  void 出金详情() throws Exception {
    Who sa = who("sa", "打码超管");
    long c = newCustomer();
    String no = "RM" + System.nanoTime();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, reason, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'REJECTED', ?, ?, 'MAIN', 'TRC20', ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, c, new BigDecimal("12.00"),
        "TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7", "客户改口说要打到 Ｔ" + FULL_TRON);
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
    try {
      JsonNode d = getOk("/api/admin/funds/withdrawals/" + id, sa);
      assertThat(d.get("reason").asString()).isEqualTo("客户改口说要打到 Tvd9ER…eSZv");
    } finally {
      jdbc.update("DELETE FROM fund_tx WHERE id = ?", id);
    }
  }
}
