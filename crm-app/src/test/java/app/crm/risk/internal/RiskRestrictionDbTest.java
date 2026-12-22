package app.crm.risk.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** B4-2 限制出金的 AC 用例：加 / 解除限制、提交被拦、审批挂起 / 重新领取、重复加。 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-risk-b4-2"})
@ActiveProfiles("test")
class RiskRestrictionDbTest {
  static final String ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static final BigDecimal SIX_THOUSAND = new BigDecimal("6000.00");

  @Autowired RiskRestrictionService restrictions;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired ApprovalCenter center;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WalletOps wallet;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;

  private <T> T tx(java.util.function.Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  private long customer(String balance) {
    String email = "risk-b42-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 19, 1, 0)));
    wallets.createBoth(id);
    tx(() -> {
      wallet.credit(id, Wallets.MAIN, new BigDecimal(balance), null);
      return null;
    });
    return id;
  }

  private String customerNo(long id) {
    return customers.get(id).no();
  }

  private Reviewer reviewer(String name) {
    String email = "risk-b42-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "SP-05"), null, "127.0.0.1");
  }

  private AdminContext ctx() {
    return new AdminContext(1L, "风控 R1", "risk-r1@example.test", "rk", Set.of("FK-01", "FK-02"), "127.0.0.1", "x", false, "ALL");
  }

  private String approvalStatus(long approvalId) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE id=?", String.class, approvalId);
  }

  private Map<String, Object> wallet(long customerId) {
    return jdbc.queryForMap("SELECT balance, frozen, debt FROM wallet WHERE customer_id=? AND kind='MAIN'", customerId);
  }

  @Test
  @DisplayName("E-48（B6-10，N13）解除限制出金：给每个安全提醒收件人发一封（客户号、操作人、原因）；加限制、重复解除（409）都不发")
  void 解除限制出金发安全提醒() {
    long c = customer("100.00");
    String like = "%解除限制出金：客户 " + app.crm.customer.api.CustomerNo.display(customerNo(c)) + "%";
    long id = ((Number) restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查资金来源", true).get("id")).longValue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ?", Integer.class, like)).as("加限制不发").isZero();
    restrictions.release(ctx(), id, "WITHDRAWAL", "核查完毕 E48", true);
    assertThat(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? ORDER BY to_addr", String.class, like))
        .containsExactly("alert1@example.test", "alert2@example.test");
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, like))
        .contains("核查完毕 E48").contains("风控 R1").contains("Withdrawal restriction lifted");
    assertThatThrownBy(() -> restrictions.release(ctx(), id, "WITHDRAWAL", "再来一次", true)).isInstanceOf(BizException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ?", Integer.class, like)).as("重复解除被拒不再发").isEqualTo(2);
  }

  @Test
  @DisplayName("AC-05-05 限制出金：6,000.00 待审批、F1 已领取 → 已挂起、领取释放、冻结不变；解除后回待领取，F1/F2 都能重新领")
  void suspendAndReleaseClaimedWithdrawal() {
    long c = customer("10000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", ADDRESS, SIX_THOUSAND, "risk-b42-" + UUID.randomUUID());
    long aid = withdrawals.approvalId(w.id());
    Reviewer f1 = reviewer("财务 F1");
    Reviewer f2 = reviewer("财务 F2");
    tx(() -> center.claim(f1, aid));
    assertThat(approvalStatus(aid)).isEqualTo("CLAIMED");

    Map<String, Object> added = restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查资金来源", true);
    long restrictionId = ((Number) added.get("id")).longValue();
    assertThat(added.get("status")).isEqualTo("ACTIVE");
    assertThat(approvalStatus(aid)).isEqualTo("SUSPENDED");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id=?", Long.class, aid)).isNull();
    assertThat(wallet(c).get("frozen")).isEqualTo(SIX_THOUSAND);
    assertThat(withdrawals.get(w.id()).status()).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-20'", Integer.class, c)).isZero();

    assertThatThrownBy(() -> tx(() -> center.claim(f1, aid)))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("SUSPENDED");
          assertThat(e.getMessage()).isEqualTo("这张单已挂起：不能领取、不能通过，挂起原因全部解除后再审");
        });

    Map<String, Object> list = center.list(f2, false);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) list.get("rows");
    Map<String, Object> row = rows.stream().filter(x -> ((Number) x.get("id")).longValue() == aid).findFirst().orElseThrow();
    assertThat(row.get("status")).isEqualTo("SUSPENDED");
    assertThat(row.get("why")).isEqualTo("SUSPENDED");
    assertThat(row.get("canAct")).isEqualTo(false);

    Map<String, Object> released = restrictions.release(ctx(), restrictionId, "WITHDRAWAL", "核查完毕", true);
    assertThat(released.get("status")).isEqualTo("RELEASED");
    assertThat(approvalStatus(aid)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id=?", Long.class, aid)).isNull();
    assertThat(wallet(c).get("frozen")).isEqualTo(SIX_THOUSAND);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-20'", Integer.class, c)).isEqualTo(1);

    assertThat(tx(() -> center.claim(f1, aid))).isTrue();
    tx(() -> {
      center.release(f1, aid);
      return null;
    });
    assertThat(tx(() -> center.claim(f2, aid))).isTrue();
    assertThat(wallet(c).get("frozen")).isEqualTo(SIX_THOUSAND);

    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='restriction' AND object_id=? AND action='加限制' AND high_risk=1",
        Integer.class, String.valueOf(restrictionId))).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='restriction' AND object_id=? AND action='解除限制' AND high_risk=1",
        Integer.class, String.valueOf(restrictionId))).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-16-55 出金单被风控挂起：审批列表显示「已挂起」，F1 点领取被拒")
  void suspendedWithdrawalShowsInApprovalList() {
    long c = customer("7000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", ADDRESS, SIX_THOUSAND, "risk-b42-" + UUID.randomUUID());
    long aid = withdrawals.approvalId(w.id());
    restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查资金来源", true);
    Reviewer f1 = reviewer("财务 F1");
    Map<String, Object> list = center.list(f1, false);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) list.get("rows");
    Map<String, Object> row = rows.stream().filter(x -> ((Number) x.get("id")).longValue() == aid).findFirst().orElseThrow();
    assertThat(row.get("status")).isEqualTo("SUSPENDED");
    assertThat(row.get("why")).isEqualTo("SUSPENDED");
    assertThat(row.get("canAct")).isEqualTo(false);
    assertThatThrownBy(() -> tx(() -> center.claim(f1, aid)))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("SUSPENDED");
        });
  }

  @Test
  @DisplayName("AC-05-06 被限制出金后提交：提示「暂不能出金，请联系客服」，不建单、不冻结")
  void restrictedSubmitIsRejected() {
    long c = customer("1000.00");
    restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查", true);
    long before = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='WITHDRAW'", Long.class, c);
    assertThatThrownBy(() -> withdrawals.submit(c, "TRC20", ADDRESS, new BigDecimal("100.00"), "risk-b42-" + UUID.randomUUID()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("WITHDRAW_RESTRICTED");
          assertThat(e.getMessage()).isEqualTo("暂不能出金，请联系客服");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='WITHDRAW'", Long.class, c)).isEqualTo(before);
    assertThat((BigDecimal) wallet(c).get("frozen")).isEqualByComparingTo("0.00");
  }

  @Test
  @DisplayName("AC-17-52 已有生效中的限制出金，再加一条：提示「已在限制中」，不新建")
  void duplicateActiveRestrictionRejected() {
    long c = customer("1000.00");
    restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查", true);
    assertThatThrownBy(() -> restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "再次核查", true))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("ALREADY_RESTRICTED");
          assertThat(e.getMessage()).isEqualTo("已在限制中");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id=? AND type='WITHDRAWAL' AND status='ACTIVE'",
        Integer.class, c)).isEqualTo(1);
  }

  @Test
  @DisplayName("B4-2 原因留空不让加；解除也要原因和二次确认")
  void reasonAndConfirmRequired() {
    long c = customer("1000.00");
    assertThatThrownBy(() -> restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", " ", true))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(400);
          assertThat(e.code()).isEqualTo("REASON_REQUIRED");
        });
    assertThatThrownBy(() -> restrictions.add(ctx(), customerNo(c), "WITHDRAWAL", "核查", false))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("CONFIRM_REQUIRED"));
  }

  @Test
  @DisplayName("数据范围（名下）：名下客户能加、能解除限制出金；别人的客户加、解除都按不存在 404，限制条数和状态不变（以前客户号 / id 和数据范围参数绑反了，名下的也 404）")
  void ownScopeAddAndRelease() {
    long c = customer("10.00");
    long mine = reviewer("销售 S").staffId();
    long other = reviewer("销售 T").staffId();
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", mine, c);
    AdminContext own = new AdminContext(mine, "销售 S", "s@example.test", "x", Set.of("FK-01", "FK-02"), "127.0.0.1", "x", false, "OWN");
    AdminContext stranger = new AdminContext(other, "销售 T", "t@example.test", "x", Set.of("FK-01", "FK-02"), "127.0.0.1", "x", false, "OWN");
    String countSql = "SELECT COUNT(*) FROM restriction WHERE customer_id = ?";

    long before = jdbc.queryForObject(countSql, Long.class, c);
    assertThatThrownBy(() -> restrictions.add(stranger, customerNo(c), "WITHDRAWAL", "核查", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThat(jdbc.queryForObject(countSql, Long.class, c)).as("范围外加限制被拒：没有新限制").isEqualTo(before);

    long id = ((Number) restrictions.add(own, customerNo(c), "WITHDRAWAL", "核查资金来源", true).get("id")).longValue();
    assertThat(jdbc.queryForObject(countSql, Long.class, c)).as("名下客户能加").isEqualTo(before + 1);

    assertThatThrownBy(() -> restrictions.release(stranger, id, "WITHDRAWAL", "解除", true))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.status()).isEqualTo(404));
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).as("范围外解除被拒：还在生效").isEqualTo("ACTIVE");

    restrictions.release(own, id, "WITHDRAWAL", "核查完毕", true);
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).isEqualTo("RELEASED");
  }
}
