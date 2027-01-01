package app.crm.funds.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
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

/**
 * B4-3 调账主流程（AC-13-02/04/51/56/58/59/60，AC-32-06）：
 * 发起不冻结，通过才动钱；普通减审批时再查可用；扣回扣到 0 记欠款；加钱先还欠款。
 */
@SpringBootTest(properties = {
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b4-3-adjustment",
    "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
class AdjustmentDbTest {
  @Autowired AdjustmentOps adjustments;
  @Autowired AdjustmentService service;
  @Autowired ApprovalCenter center;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WalletOps wallet;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;

  private <T> T tx(java.util.function.Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> body.get());
  }

  /** #177 方向 B：生产里调钱包写入口的事务第一步都先锁客户行（还欠款会写站内信，写入口断言本事务已锁客户行）；夹具照这样先锁再调 */
  private <T> T txLocked(long customerId, java.util.function.Supplier<T> body) {
    return new TransactionTemplate(txm).execute(s -> {
      customers.lockForUpdate(customerId);
      return body.get();
    });
  }

  private long customer(String balance) {
    String email = "b43-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 19, 3, 0)));
    wallets.createBoth(id);
    if (new BigDecimal(balance).signum() > 0) tx(() -> { wallet.credit(id, Wallets.MAIN, new BigDecimal(balance), null); return null; });
    return id;
  }

  private Reviewer staff(String name, String perm) {
    String email = "b43-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, perm), null, "127.0.0.1");
  }

  private AdminContext ctx(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
  }

  private long approvalId(long fundTxId) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(fundTxId));
  }

  private Map<String, Object> adj(long fundTxId) {
    return jdbc.queryForMap("SELECT adj_direction AS direction, adj_source AS source, recon_diff_id, actual_amount, debt_amount,"
        + " reviewed_by FROM fund_tx WHERE id=?", fundTxId);
  }

  private long create(AdminContext c, long customerId, String dir, String amount, String source, Long diff, String why) {
    return adjustments.createForCustomer(c, customerId, dir, new BigDecimal(amount), source, diff, why);
  }

  @Test
  @DisplayName("AC-13-02 普通 +20：F1 发起不冻结、F1 不能审自己、F2 通过后钱包 120、流水一条、E-18；原因仍是员工写的（后台 B3）")
  void ac1302NormalAdd() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "20.00", AdjustmentOps.NORMAL, null, "补偿");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("PENDING");
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
    assertThat(adj(id).get("actual_amount")).isNull();

    long aid = approvalId(id);
    assertThatThrownBy(() -> tx(() -> { center.claim(f1, aid); return null; }))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(403);
          assertThat(e.code()).isEqualTo("SELF_INITIATED");
        });
    tx(() -> { center.claim(f2, aid); return null; });
    tx(() -> { center.approve(f2, aid); return null; });

    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("120.00");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("DONE");
    assertThat(adj(id).get("actual_amount")).isEqualTo(new BigDecimal("20.00"));
    assertThat(jdbc.queryForList("SELECT type FROM fund_tx WHERE customer_id=?", String.class, c))
        .containsExactly("ADJUSTMENT");
    assertThat(jdbc.queryForList("SELECT event FROM customer_notice WHERE customer_id=? AND event='E-18'", String.class, c)).hasSize(1);
    // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工写的原因不进客户站内信
    assertThat(jdbc.queryForObject("SELECT CONCAT(body_zh, '|', body_en) FROM customer_notice WHERE customer_id=? AND event='E-18'", String.class, c))
        .contains("人工调整 +20.00 USDT").doesNotContain("补偿").doesNotContain("原因");

    // 后台 B3（crm-batch-b#2，Amos 01-01 定，同资金第 11 条）：审批通过不覆盖员工写的原因；后台调账详情、调账列表、资金流水详情都显示它，"调账审批通过"只进状态变更审计
    assertThat(jdbc.queryForObject("SELECT reason FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("补偿");
    AdminContext all = ctx(f2);
    assertThat(service.detail(id, all).get("reason")).as("后台调账详情").isEqualTo("补偿");
    assertThat(service.list(all, 50, null, null, null).items()).as("后台调账列表")
        .filteredOn(m -> ((Number) m.get("id")).longValue() == id).singleElement().extracting(m -> m.get("reason")).isEqualTo("补偿");
    assertThat(ledger.detail(all, id).get("reason")).as("后台资金流水详情").isEqualTo("补偿");
    assertThat(jdbc.queryForList("SELECT reason FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND action='资金单状态变更'", String.class,
        String.valueOf(id))).containsExactly("调账审批通过");
  }

  @Autowired app.crm.funds.ledger.FundLedgerService ledger;

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）：超管发起 -30 调账、自己领取、自己通过 → 照常执行（钱包 70、流水一条），审计\"领取\"\"通过\"标管理员单人完成，发一条高级提醒")
  void adminAloneAdjustment() {
    long c = customer("100.00");
    Reviewer sa0 = staff("超管 SA", "ZJ-08");
    Reviewer sa = new Reviewer(sa0.staffId(), sa0.name(), sa0.emailLc(), true, sa0.perms(), null, "127.0.0.1");
    long id = create(ctx(sa), c, AdjustmentOps.SUBTRACT, "30.00", AdjustmentOps.NORMAL, null, "扣回");
    long aid = approvalId(id);
    tx(() -> { center.claim(sa, aid); return null; });
    tx(() -> { center.approve(sa, aid); return null; });
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("70.00");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("DONE");
    assertThat(((Number) adj(id).get("reviewed_by")).longValue()).isEqualTo(sa.staffId());
    for (String action : java.util.List.of("领取", "通过")) {
      assertThat(jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type='approval' AND object_id=? AND action=?",
          String.class, String.valueOf(aid), action)).contains("管理员单人完成");
    }
    String no = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id=?", String.class, aid);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key=? AND level='HIGH'", Integer.class, "ADMIN_ALONE:" + no)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT body_zh FROM mt_alert WHERE open_key=?", String.class, "ADMIN_ALONE:" + no)).contains("30.00 USDT");
  }

  @Test
  @DisplayName("管理员单人完成（Amos 12-23）的反面：非管理员 F1 自己发起的调账自己领取仍 403 SELF_INITIATED，审批单、钱包、审计、提醒都不变")
  void nonAdminSelfAdjustmentRefused() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "20.00", AdjustmentOps.NORMAL, null, "补偿");
    long aid = approvalId(id);
    int audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    int alerts = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class);
    assertThatThrownBy(() -> tx(() -> { center.claim(f1, aid); return null; }))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(403);
          assertThat(e.code()).isEqualTo("SELF_INITIATED");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).isEqualTo(audits);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert", Integer.class)).isEqualTo(alerts);
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id=?", String.class, aid)).isEqualTo("PENDING");
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-13-02 后台调账列表按状态 / 来源筛、详情带方向和审批单")
  void ac1302ListAndDetail() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "20.00", AdjustmentOps.NORMAL, null, "补偿");
    var page = adjustments.list(ctx(f1), 50, null, "PENDING", "NORMAL");
    assertThat(page.items()).anySatisfy(m -> {
      assertThat(((Number) m.get("id")).longValue()).isEqualTo(id);
      assertThat(m.get("direction")).isEqualTo("ADD");
      assertThat(m.get("source")).isEqualTo("NORMAL");
      assertThat(m.get("customerNo")).isNotNull();
    });
    Map<String, Object> d = adjustments.detail(id, ctx(f1));
    assertThat(d.get("status")).isEqualTo("PENDING");
    assertThat(d.get("direction")).isEqualTo("ADD");
    assertThat(d.get("source")).isEqualTo("NORMAL");
    assertThat(d.get("customerNo")).isNotNull();
    assertThat(d.get("approval")).isInstanceOf(Map.class);
  }

  @Test
  @DisplayName("AC-13-04 普通 +20 被驳回：调账单已驳回、钱包仍 100")
  void ac1304Reject() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "20.00", AdjustmentOps.NORMAL, null, "补偿");
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); center.reject(f2, aid, "资料不全"); return null; });
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("REJECTED");
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-13-51 可用 40 发起普通 -50 提示不能调成负数；-40 能发起")
  void ac1351CannotNegative() {
    long c = customer("100.00");
    tx(() -> { wallet.freeze(c, Wallets.MAIN, new BigDecimal("60.00"), null); return null; });
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    assertThatThrownBy(() -> create(ctx(f1), c, AdjustmentOps.SUBTRACT, "50.00", AdjustmentOps.NORMAL, null, "修正"))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(400);
          assertThat(e.code()).isEqualTo("AVAILABLE_INSUFFICIENT");
          assertThat(e.getMessage()).isEqualTo("不能调成负数");
        });
    long id = create(ctx(f1), c, AdjustmentOps.SUBTRACT, "40.00", AdjustmentOps.NORMAL, null, "修正");
    assertThat(id).isPositive();
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-13-56 发起 -80 后可用只剩 50：通过被拦 409 HANDLER_REJECTED，钱包不变")
  void ac1356ApproveChecksAgain() {
    long c = customer("100.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.SUBTRACT, "80.00", AdjustmentOps.NORMAL, null, "修正");
    tx(() -> { wallet.freeze(c, Wallets.MAIN, new BigDecimal("50.00"), null); return null; });
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); return null; });
    assertThatThrownBy(() -> tx(() -> { center.approve(f2, aid); return null; }))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("HANDLER_REJECTED");
          assertThat(e.getMessage()).contains("可用余额不足");
        });
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("PENDING");
  }

  /** 一条差异，已由 {@code claimer} 领取（第 6 批 B6-3 起只有领取人能从差异发起扣回） */
  private long diff(long customerId, String amount, Reviewer claimer) {
    return diff(customerId, "TOPUP_REVERSED", amount, claimer);
  }

  private long diff(long customerId, String type, String amount, Reviewer claimer) {
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, party_amount, status, claimed_by, claimed_at_utc,"
        + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURDATE(), 'TOPUP', ?, ?, ?, ?, ?, 'PROCESSING', ?, NOW(3), NOW(3), NOW(3), 1)",
        type, "b43-" + UUID.randomUUID(), customerId, new BigDecimal(amount), new BigDecimal(amount), claimer.staffId());
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  private String code(Runnable r) {
    try {
      r.run();
      return "OK";
    } catch (BizException e) {
      assertThat(e.status()).isEqualTo(400);
      return e.code();
    }
  }

  private long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  @Test
  @DisplayName("B304 / #118 / #119 TopUP 冲正、出金退回后又付的差异：扣回只能扣主钱包、金额等于差异上的 crm 金额，不符 400 DIFF_WALLET / DIFF_AMOUNT"
      + " 且不建调账单、差异不动、不记审计；等额主钱包能发起；别的差异类型（TopUP 金额不符）少扣、扣佣金钱包照旧")
  void clawbackOnlyExactMainForReversedAndPaidAfterRefund() {
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    AdminContext c1 = ctx(f1);
    for (String type : List.of("TOPUP_REVERSED", "PAYOUT_PAID_AFTER_REFUND")) {
      long c = customer("100.00");
      wallets.createBoth(c);
      String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c);
      long d = diff(c, type, "100.00", f1);
      // 出金退回后又付的，先改判已完成才能扣回（B6-5，R-05-16）：这里直接标成已改判
      if ("PAYOUT_PAID_AFTER_REFUND".equals(type)) jdbc.update("UPDATE recon_diff SET handle_method='REJUDGE' WHERE id=?", d);
      long fund0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", c);
      long audit0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type='recon_diff' AND object_id=?", String.valueOf(d));
      assertThat(code(() -> service.create(c1, no, Wallets.MAIN, AdjustmentOps.SUBTRACT, new BigDecimal("100.01"), AdjustmentOps.CLAWBACK, d, "多扣")))
          .as(type + " 多扣").isEqualTo("DIFF_AMOUNT");
      assertThat(code(() -> service.create(c1, no, Wallets.MAIN, AdjustmentOps.SUBTRACT, new BigDecimal("99.99"), AdjustmentOps.CLAWBACK, d, "少扣")))
          .as(type + " 少扣").isEqualTo("DIFF_AMOUNT");
      assertThat(code(() -> service.create(c1, no, Wallets.COMMISSION, AdjustmentOps.SUBTRACT, new BigDecimal("100.00"), AdjustmentOps.CLAWBACK, d, "扣佣金钱包")))
          .as(type + " 扣佣金钱包").isEqualTo("DIFF_WALLET");
      assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", c)).as(type + " 被拒不建调账单").isEqualTo(fund0);
      assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type='recon_diff' AND object_id=?", String.valueOf(d))).as(type + " 被拒不记审计").isEqualTo(audit0);
      assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id=?", String.class, d)).as(type + " 被拒差异不动").isEqualTo("PROCESSING");
      assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("100.00");

      long id = service.create(c1, no, null, AdjustmentOps.SUBTRACT, new BigDecimal("100.00"), AdjustmentOps.CLAWBACK, d, "等额扣回主钱包");
      assertThat(((Number) adj(id).get("recon_diff_id")).longValue()).isEqualTo(d);
      assertThat(jdbc.queryForObject("SELECT wallet_kind FROM fund_tx WHERE id=?", String.class, id)).isEqualTo(Wallets.MAIN);
      assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id=?", String.class, d)).as(type + " 等额主钱包能发起").isEqualTo("WAITING_ADJUSTMENT");
    }

    // 别的非佣金差异类型行为不变：TopUP 金额不符，少扣、扣佣金钱包都照旧能发起
    long c = customer("100.00");
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c);
    long partial = service.create(c1, no, Wallets.MAIN, AdjustmentOps.SUBTRACT, new BigDecimal("30.00"), AdjustmentOps.CLAWBACK,
        diff(c, "TOPUP_AMOUNT_MISMATCH", "100.00", f1), "金额不符少扣");
    assertThat(adj(partial).get("source")).isEqualTo(AdjustmentOps.CLAWBACK);
    long commission = service.create(c1, no, Wallets.COMMISSION, AdjustmentOps.SUBTRACT, new BigDecimal("100.00"), AdjustmentOps.CLAWBACK,
        diff(c, "TOPUP_AMOUNT_MISMATCH", "100.00", f1), "金额不符扣佣金钱包");
    assertThat(jdbc.queryForObject("SELECT wallet_kind FROM fund_tx WHERE id=?", String.class, commission)).isEqualTo(Wallets.COMMISSION);
  }

  @Test
  @DisplayName("AC-13-58 扣回 100：余额 30、欠款 70；再入金 100 还清欠款、余额 30；差异已处理、E-18")
  void ac1358Clawback() {
    long c = customer("30.00");
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long d = diff(c, "100.00", f1);
    long id = create(ctx(f1), c, AdjustmentOps.SUBTRACT, "100.00", AdjustmentOps.CLAWBACK, d, "出金已退回钱包后 TopUP 又付了");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id=?", String.class, d)).isEqualTo("WAITING_ADJUSTMENT");
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); center.approve(f2, aid); return null; });
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("0.00");
    assertThat(s.debt()).isEqualByComparingTo("70.00");
    assertThat(adj(id).get("actual_amount")).isEqualTo(new BigDecimal("30.00"));
    assertThat(adj(id).get("debt_amount")).isEqualTo(new BigDecimal("70.00"));
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id=?", String.class, d)).isEqualTo("DONE");

    txLocked(c, () -> { wallet.credit(c, Wallets.MAIN, new BigDecimal("100.00"), null); return null; });
    WalletOps.State after = wallet.read(c, Wallets.MAIN);
    assertThat(after.balance()).isEqualByComparingTo("30.00");
    assertThat(after.debt()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE wallet_id=(SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN')"
        + " ORDER BY id", String.class, c)).containsSubsequence("CLAWBACK", "REPAY", "CREDIT");
  }

  @Test
  @DisplayName("AC-13-59 欠款 70 时普通 +100：欠款 0、余额 30；流水调账 +100、还欠款 -70")
  void ac1359AddRepaysDebt() {
    long c = customer("0.00");
    tx(() -> { wallet.claw(c, Wallets.MAIN, new BigDecimal("70.00"), null); return null; });
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "100.00", AdjustmentOps.NORMAL, null, "补偿");
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); center.approve(f2, aid); return null; });
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("30.00");
    assertThat(s.debt()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE wallet_id=(SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN')"
        + " ORDER BY id", String.class, c)).containsSubsequence("CLAWBACK", "REPAY", "CREDIT");
  }

  @Test
  @DisplayName("AC-13-60 有 70 冻结时扣回 100：余额 70、冻结 70、欠款 70；解冻先还欠款")
  void ac1360Frozen() {
    long c = customer("100.00");
    tx(() -> { wallet.freeze(c, Wallets.MAIN, new BigDecimal("70.00"), null); return null; });
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.SUBTRACT, "100.00", AdjustmentOps.CLAWBACK, diff(c, "100.00", f1), "扣回");
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); center.approve(f2, aid); return null; });
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("70.00");
    assertThat(s.frozen()).isEqualByComparingTo("70.00");
    assertThat(s.debt()).isEqualByComparingTo("70.00");
    txLocked(c, () -> { wallet.unfreeze(c, Wallets.MAIN, new BigDecimal("70.00"), null); return null; });
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("0.00");
    assertThat(wallet.read(c, Wallets.MAIN).debt()).isEqualByComparingTo("0.00");
  }

  @Test
  @DisplayName("AC-32-06 客户被禁用时调账通过：钱包照动，但不发站内信")
  void ac3206DisabledNoNotice() {
    long c = customer("0.00");
    jdbc.update("UPDATE customer SET status='DISABLED' WHERE id=?", c);
    Reviewer f1 = staff("财务 F1", "ZJ-08");
    Reviewer f2 = staff("财务 F2", "ZJ-08");
    long id = create(ctx(f1), c, AdjustmentOps.ADD, "10.00", AdjustmentOps.NORMAL, null, "补偿");
    long aid = approvalId(id);
    tx(() -> { center.claim(f2, aid); center.approve(f2, aid); return null; });
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForList("SELECT id FROM customer_notice WHERE customer_id=?", Long.class, c)).isEmpty();
  }

  @Test
  @DisplayName("AC-04-54 欠款 70 时入金 100：欠款 0、可用 30，资金记录有入金和还欠款通知")
  void ac0454DepositRepaysDebt() {
    long c = customer("0.00");
    tx(() -> { wallet.claw(c, Wallets.MAIN, new BigDecimal("70.00"), null); return null; });
    txLocked(c, () -> { wallet.credit(c, Wallets.MAIN, new BigDecimal("100.00"), null); return null; });
    WalletOps.State s = wallet.read(c, Wallets.MAIN);
    assertThat(s.balance()).isEqualByComparingTo("30.00");
    assertThat(s.debt()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForList("SELECT kind FROM wallet_ledger WHERE wallet_id=(SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN')"
        + " ORDER BY id", String.class, c)).containsSubsequence("CLAWBACK", "REPAY", "CREDIT");
  }
}
