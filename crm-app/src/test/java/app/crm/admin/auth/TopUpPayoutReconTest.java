package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.recon.api.ReconOps;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-5 出金付款对账、退回置灰、改判已完成（任务书 -4 B6-5；说明书 R-05-14、R-05-16、R-13-03、R-13-05、R-13-07、R-12-09～12）。
 * 主流程：对账发现"crm 付款状态不明、TopUP 已付款"→ 退回按钮置灰；已退回钱包后 TopUP 又付了 → 单子不动、记差异 → 改判已完成（写业绩）→ 扣回调账 → 钱不多不少。
 * 并发都用闸门（锁住出金单那一行）+ data_lock_waits，不靠睡。只用假 TopUP（FakeTopUp），回调不自动投递（测试自己调 handle）。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-topup-payout-recon")
class TopUpPayoutReconTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/recon/diffs";
  static final String GATE_WITHDRAWAL = "SELECT id FROM fund_tx WHERE id = ? FOR UPDATE";
  static final String GATE_CUSTOMER = "SELECT id FROM customer WHERE id = ? FOR UPDATE";
  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("pr-key", "pr-secret", new Clock() {
    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.instant();
    }
  });

  static {
    TOPUP.start();
  }

  @DynamicPropertySource
  static void topup(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "pr-key");
    r.add("crm.payment.topup.secret", () -> "pr-secret");
  }

  @Autowired ReconOps recon;
  @Autowired TopUpCallbackService callback;
  @Autowired DepositAddressService addresses;
  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired FundTxService funds;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  @BeforeEach
  void setUpTopUp() {
    now = clock;
    TOPUP.reset();
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    now = Clock.systemUTC();
  }

  // ---------------------------------------------------------------- 造数据

  /** 一个已认证客户，钱包经 TopUP 入金 {@code amount}（回调正常投递） */
  long customer(String amount) {
    String email = "b65-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    addresses.address(id, "TRC20");
    wallets.createBoth(id);
    if (amount != null) deposit(id, amount);
    return id;
  }

  void deposit(long c, String amount) {
    String address = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, c);
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address, amount).orElseThrow();
    callback.handle(cb.body(), cb.headers());
  }

  /** 提交 → 财务领取、通过（接口）→ 通过后同一线程已发 TopUP：付款中、有付款编号 */
  WithdrawalPayoutOps.View paying(long c, String amount, Who approver) throws Exception {
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal(amount), "b65-" + System.nanoTime());
    long aid = withdrawals.approvalId(w.id());
    post("/api/admin/approvals/" + aid + "/claim", approver).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", approver).andExpect(status().isOk());
    w = withdrawals.get(w.id());
    assertThat(w.status()).as("通过后付款中").isEqualTo(WithdrawalPayoutOps.PAYING);
    assertThat(w.payoutNo()).as("已有付款编号").isNotNull();
    return w;
  }

  /** TopUP 回"付款失败"（回调投递）→ crm 付款状态不明（payout_state FAILED），财务可退回 */
  void topUpFailed(WithdrawalPayoutOps.View w) {
    FakeTopUp.Callback cb = TOPUP.moveWithdrawal(w.payoutNo(), "failed", null, "chain error");
    callback.handle(cb.body(), cb.headers());
    assertThat(withdrawals.get(w.id()).status()).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
  }

  /** TopUP 那边变成已付款；返回这条回调（测试决定投不投） */
  FakeTopUp.Callback topUpPaid(WithdrawalPayoutOps.View w) {
    return TOPUP.moveWithdrawal(w.payoutNo(), "completed", "ab" + Long.toHexString(System.nanoTime()) + "cd", null);
  }

  void refund(WithdrawalPayoutOps.View w, Who f) throws Exception {
    post("/api/admin/funds/withdrawals/" + w.id() + "/refund", f, Map.of("reason", "TopUP 后台显示失败")).andExpect(status().isOk());
    assertThat(withdrawals.get(w.id()).status()).isEqualTo("REFUNDED");
    // crm-batch-b#2（#332 审查 🟡1）：出金详情写出谁退回的（名字）
    tools.jackson.databind.JsonNode d = getOk("/api/admin/funds/withdrawals/" + w.id(), f);
    assertThat(d.get("refundedByName").asString()).isEqualTo(f.s().name());
    assertThat(d.get("refundedBy").asLong()).isEqualTo(f.id());
  }

  WalletOps.State state(long c) {
    return wallet.read(c, Wallets.MAIN);
  }

  String statusOf(WithdrawalPayoutOps.View w) {
    return withdrawals.get(w.id()).status();
  }

  Long diffId(String type, String ref) {
    List<Long> ids = jdbc.queryForList("SELECT id FROM recon_diff WHERE party = 'TOPUP' AND diff_type = ? AND ref_no = ?", Long.class, type, ref);
    return ids.isEmpty() ? null : ids.get(0);
  }

  long diffs(String ref) {
    return count("SELECT COUNT(*) FROM recon_diff WHERE ref_no = ?", ref);
  }

  long todoCount(Who w) throws Exception {
    for (JsonNode n : getOk("/api/admin/home/todos", w).get("items")) {
      if ("RECON_DIFF".equals(n.get("source").asString())) return Long.parseLong(n.get("titleZh").asString().split(" ")[0]);
    }
    return 0;
  }

  long withdrawPerf(long c) {
    return count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND event_type = 'WITHDRAW'", c);
  }

  long settles(long c) {
    return count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE w.customer_id = ? AND w.kind = 'MAIN' AND l.kind = 'SETTLE'", c);
  }

  JsonNode detail(WithdrawalPayoutOps.View w, Who f) throws Exception {
    return getOk("/api/admin/funds/withdrawals/" + w.id(), f);
  }

  LocalDate today() {
    return ServerTime.serverDay(clock.instant());
  }

  /** F1 领取 → 改判已完成 → F1 发起扣回 {@code amount}（MAIN）→ F2 领取、通过；返回调账单 id */
  long clawback(long c, long diff, String amount, Who f1, Who f2) throws Exception {
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
    long adj = body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "SUBTRACT",
        "amount", new BigDecimal(amount), "source", "CLAWBACK", "reconDiffId", diff, "reason", "出金已退回钱包后 TopUP 又付了，扣回")).andExpect(status().isOk()))
        .get("id").asLong();
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, diff)).as("发起后等调账审批").isEqualTo("WAITING_ADJUSTMENT");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    return adj;
  }

  // ---------------------------------------------------------------- 主流程

  @Test
  @DisplayName("AC-13-55 AC-05-54：出金 6,000.00 TopUP 回付款失败 → crm 付款状态不明（能退回）；TopUP 后来其实付了（回调丢了）→ 跑 TopUP 出金对账 → "
      + "差异\"付款状态不一致（TopUP 已付款）\"、财务待办 +1；退回按钮置灰、原因\"TopUP 已付款（对账差异 x）\"，退回接口 409、钱不动；重跑对账只更新同一条")
  void AC_13_55_对账发现已付款退回置灰() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("10000.00");
    WithdrawalPayoutOps.View w = paying(c, "6000.00", f1);
    topUpFailed(w);
    assertThat(detail(w, f1).get("refundable").asBoolean()).as("付款失败：本来能退").isTrue();
    long todo0 = todoCount(f1);

    topUpPaid(w); // TopUP 那边已付款，回调没到（不投递）
    ReconOps.Batch b = recon.runTopUpPayouts(today());
    assertThat(b.party()).isEqualTo(ReconOps.PARTY_TOPUP_PAYOUT);
    assertThat(b.newDiffs()).isGreaterThanOrEqualTo(1);
    Long d = diffId("PAYOUT_STATUS_MISMATCH", w.txNo());
    assertThat(d).as("差异：付款状态不一致（TopUP 已付款）").isNotNull();
    Map<String, Object> row = jdbc.queryForMap("SELECT customer_id, crm_amount, party_amount, status, detail FROM recon_diff WHERE id = ?", d);
    assertThat(((Number) row.get("customer_id")).longValue()).isEqualTo(c);
    assertThat((BigDecimal) row.get("crm_amount")).isEqualByComparingTo("6000.00");
    assertThat((BigDecimal) row.get("party_amount")).isEqualByComparingTo("6000.00");
    assertThat(row.get("status")).isEqualTo("OPEN");
    assertThat((String) row.get("detail")).as("两边状态写进说明").contains("付款状态不明").contains("TopUP：已付款");
    assertThat(todoCount(f1)).as("财务待办 +1").isEqualTo(todo0 + 1);

    // AC-05-54：退回置灰、写原因；硬调接口也被挡，钱不动、不记审计
    JsonNode det = detail(w, f1);
    assertThat(det.get("refundable").asBoolean()).as("退回按钮置灰").isFalse();
    assertThat(det.get("refundBlockedReason").asString()).isEqualTo("TopUP 已付款（对账差异 " + d + "）");
    // crm-batch-b#1（遗留 资金 B3）：原因另给码 + 差异号，英文界面按码翻译
    assertThat(det.get("refundBlockedCode").asString()).isEqualTo("PAID_DIFF");
    assertThat(det.get("refundBlockedDiff").asLong()).isEqualTo(d);
    long audits0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ?", String.valueOf(w.id()));
    post("/api/admin/funds/withdrawals/" + w.id() + "/refund", f1, Map.of("reason", "退回")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("WITHDRAW_REFUND_BLOCKED"))
        .andExpect(jsonPath("$.reason").value("PAID_DIFF")).andExpect(jsonPath("$.diff").value(d));
    assertThat(statusOf(w)).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
    assertThat(state(c).balance()).as("钱不动：余额（含冻结）").isEqualByComparingTo("10000.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("6000.00");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ?", String.valueOf(w.id()))).as("被挡不记审计").isEqualTo(audits0);

    // 重跑：同一条只更新
    recon.runTopUpPayouts(today());
    assertThat(diffs(w.txNo())).as("日对账再见到同一单只更新").isEqualTo(1);
    assertThat(count("SELECT seen_count FROM recon_diff WHERE id = ?", d)).isEqualTo(2);
  }

  @Test
  @DisplayName("AC-05-60（主流程）：Budi 余额 10,000.00，出金 6,000.00 付款失败、财务退回钱包（余额 10,000.00）→ TopUP 又回\"已付款\" → 单子不自动变、钱包不动、"
      + "差异\"已退回后又付\" + 财务待办；F1 领取、改判已完成（单子已完成、审计），F1 发起扣回 6,000.00、F2 通过 → 余额 4,000.00、差异自动已处理；只结算 0 次、业绩只一条")
  void AC_05_60_退回后又付改判扣回() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("10000.00");
    WithdrawalPayoutOps.View w = paying(c, "6000.00", f2);
    topUpFailed(w);
    refund(w, f1);
    assertThat(state(c).balance()).as("退回后余额 10,000.00").isEqualByComparingTo("10000.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(withdrawPerf(c)).as("退回钱包不写业绩").isZero();
    long todo0 = todoCount(f1);

    // TopUP 又回"已付款"（回调）
    FakeTopUp.Callback paid = topUpPaid(w);
    callback.handle(paid.body(), paid.headers());
    assertThat(statusOf(w)).as("单子不自动变").isEqualTo("REFUNDED");
    assertThat(state(c).balance()).as("钱包不动").isEqualByComparingTo("10000.00");
    assertThat(settles(c)).as("没有结算").isZero();
    Long d = diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo());
    assertThat(d).as("差异：出金已退回钱包后 TopUP 又付了").isNotNull();
    assertThat(todoCount(f1)).as("财务待办 +1").isEqualTo(todo0 + 1);
    // 回调重发、日对账再见到：只更新同一条
    callback.handle(TOPUP.redeliver(paid).body(), TOPUP.redeliver(paid).headers());
    recon.runTopUpPayouts(today());
    assertThat(diffs(w.txNo())).as("同一单只一条差异").isEqualTo(1);
    assertThat(statusOf(w)).isEqualTo("REFUNDED");

    // 领取 → 按钮"改判已完成"（还不能扣回）
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    JsonNode listed = getOk(BASE + "?q=" + w.txNo(), f1).get("items").get(0);
    assertThat(listed.get("actions").toString()).contains("rejudge").doesNotContain("clawback");
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
    long adjAudits0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d));
    long adjTx0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("6000.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "没改判先扣")).andExpect(status().isConflict());
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).as("没改判不能扣回").isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d))).as("被拒不记审计").isEqualTo(adjAudits0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).as("被拒不建调账单").isEqualTo(adjTx0);
    // 别人（没领取）改判被挡
    long audits0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()));
    post(BASE + "/" + d + "/rejudge", f2, Map.of("reason", "x")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", " ")).andExpect(status().isBadRequest());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()))).isEqualTo(audits0);
    assertThat(statusOf(w)).isEqualTo("REFUNDED");

    // 改判已完成
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "TopUP 后台付款记录已核对")).andExpect(status().isOk())
        .andExpect(jsonPath("$.withdrawalStatus").value("DONE"));
    assertThat(statusOf(w)).as("出金单已完成").isEqualTo("DONE");
    assertThat(state(c).balance()).as("改判不动钱包").isEqualByComparingTo("10000.00");
    assertThat(settles(c)).as("改判不结算（钱在退回时已回到可用，靠扣回调账扣）").isZero();
    assertThat(withdrawPerf(c)).as("改判那一刻写一条出金业绩").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT amount FROM perf_event WHERE customer_id = ? AND event_type = 'WITHDRAW'", BigDecimal.class, c))
        .isEqualByComparingTo("-6000.00");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()))).as("审计").isEqualTo(1);
    Map<String, Object> dr = jdbc.queryForMap("SELECT status, handle_method FROM recon_diff WHERE id = ?", d);
    assertThat(dr.get("status")).as("差异还在处理中（等扣回）").isEqualTo("PROCESSING");
    assertThat(dr.get("handle_method")).isEqualTo("REJUDGE");
    listed = getOk(BASE + "?q=" + w.txNo(), f1).get("items").get(0);
    assertThat(listed.get("actions").toString()).contains("clawback").doesNotContain("rejudge");
    // 再改判一次被挡
    long rejAudits0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()));
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "再点一次")).andExpect(status().isConflict());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()))).as("被拒不记审计").isEqualTo(rejAudits0);
    assertThat(withdrawPerf(c)).isEqualTo(1);

    // 扣回只能等额扣主钱包（B304、#118、#119 审查，第 3 次）：多扣、扣佣金钱包都 400 带错误码，不建调账单、差异不动、不记审计
    long fund0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c);
    long diffAudits0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d));
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("6000.01"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "多扣")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no, "walletKind", "COMMISSION", "direction", "SUBTRACT", "amount", new BigDecimal("6000.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣佣金钱包")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_WALLET"));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c)).as("被拒不建调账单").isEqualTo(fund0);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d))).as("被拒不记审计").isEqualTo(diffAudits0);
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).as("被拒差异不动").isEqualTo("PROCESSING");

    // 扣回 6,000.00
    clawback(c, d, "6000.00", f1, f2);
    assertThat(state(c).balance()).as("余额 4,000.00").isEqualByComparingTo("4000.00");
    assertThat(state(c).debt()).isEqualByComparingTo("0.00");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).as("调账执行时差异自动已处理").isEqualTo("DONE");
    assertThat(todoCount(f1)).as("待办回到原来").isEqualTo(todo0);
  }

  @Test
  @DisplayName("AC-13-58：\"已退回后又付\"要扣回 100.00、Budi 余额 30.00 冻结 0 → F1 发起扣回、F2 通过 → 余额 0、欠款 70.00，调账单实扣 30.00 欠 70.00；"
      + "之后入金 100.00 → 余额 30.00、欠款 0；流水调账扣回、还欠款、入金 3 条（流水记法和 AC 原文的差别见用例内注释）；客户收到\"已用入账归还欠款 70.00\"")
  void AC_13_58_扣回不够记欠款() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("130.00");
    WithdrawalPayoutOps.View w = paying(c, "100.00", f2);
    topUpFailed(w);
    refund(w, f1);
    // 客户又出了一笔 100.00 正常完成：余额 30.00、冻结 0
    WithdrawalPayoutOps.View w2 = paying(c, "100.00", f2);
    FakeTopUp.Callback ok = TOPUP.moveWithdrawal(w2.payoutNo(), "completed", "ee" + System.nanoTime(), null);
    callback.handle(ok.body(), ok.headers());
    assertThat(state(c).balance()).isEqualByComparingTo("30.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");

    FakeTopUp.Callback paid = topUpPaid(w);
    callback.handle(paid.body(), paid.headers());
    long d = diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo());
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "TopUP 已付")).andExpect(status().isOk());
    long walletId = jdbc.queryForObject("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", Long.class, c);
    long ledger0 = count("SELECT COALESCE(MAX(id), 0) FROM wallet_ledger WHERE wallet_id = ?", walletId);

    long adj = clawback(c, d, "100.00", f1, f2);
    assertThat(state(c).balance()).as("余额 0").isEqualByComparingTo("0.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(state(c).debt()).as("欠款 70.00").isEqualByComparingTo("70.00");
    Map<String, Object> a = jdbc.queryForMap("SELECT actual_amount, debt_amount FROM fund_tx WHERE id = ?", adj);
    assertThat((BigDecimal) a.get("actual_amount")).as("实扣 30.00").isEqualByComparingTo("30.00");
    assertThat((BigDecimal) a.get("debt_amount")).as("欠款 70.00").isEqualByComparingTo("70.00");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).isEqualTo("DONE");

    deposit(c, "100.00");
    assertThat(state(c).balance()).as("入金后余额 30.00").isEqualByComparingTo("30.00");
    assertThat(state(c).debt()).as("欠款 0").isEqualByComparingTo("0.00");
    // 流水：扣回 −30.00（后 0、欠 70）；入金 100.00 记成"还欠款（欠款 70 → 0）"+"入金 +30.00（后 30.00）"——这是第 4 批 B4-6 现有的记法，
    // 和 AC-13-58 写的"入金 +100（后 100）、还欠款 −70（后 30）"不一样，已报、进待统一修复清单；这里只断言钱对、三类都在
    List<Map<String, Object>> ledger = jdbc.queryForList("SELECT kind, delta, after_balance, after_debt FROM wallet_ledger WHERE wallet_id = ? AND id > ?"
        + " AND kind IN ('CLAWBACK', 'CREDIT', 'REPAY') ORDER BY id", walletId, ledger0);
    assertThat(ledger).extracting(l -> (String) l.get("kind")).as("调账扣回、还欠款、入金共 3 条").containsExactly("CLAWBACK", "REPAY", "CREDIT");
    assertThat((BigDecimal) ledger.get(0).get("delta")).as("扣回实扣 30.00").isEqualByComparingTo("-30.00");
    assertThat((BigDecimal) ledger.get(0).get("after_debt")).isEqualByComparingTo("70.00");
    assertThat((BigDecimal) ledger.get(1).get("after_debt")).as("还欠款后欠款 0").isEqualByComparingTo("0.00");
    assertThat((BigDecimal) ledger.get(2).get("after_balance")).as("入金后余额 30.00").isEqualByComparingTo("30.00");
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND body_zh LIKE ?", c, "%归还欠款 70.00%")).as("客户收到还欠款站内信").isEqualTo(1);
  }

  @Test
  @DisplayName("AC-12-62：张三名下 Rina，出金 100.00 12-09 进入付款状态不明，12-10 09:30 退回钱包，10:00 转给李四；12-10 14:00 TopUP 又付了、财务改判 → "
      + "退回时不记业绩；李四 12-10 出金 −100.00；张三 12-09、12-10 都没有出金业绩")
  void AC_12_62_改判那一刻的销售() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Staff zs = staff("sl", "张三");
    Staff ls = staff("sl", "李四");
    long c = customer("1000.00");
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", zs.id(), c);
    jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id = ?", c);
    Instant switchAt = Instant.parse("2026-12-10T08:00:00Z");
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?, 'DEFAULT', NULL, ?, UTC_TIMESTAMP(3))", c, zs.id(), LocalDateTime.ofInstant(switchAt, ZoneOffset.UTC));
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?, 'DEFAULT', ?, NULL, UTC_TIMESTAMP(3))", c, ls.id(), LocalDateTime.ofInstant(switchAt, ZoneOffset.UTC));

    WithdrawalPayoutOps.View w = paying(c, "100.00", f2);
    LocalDate d09 = today();
    topUpFailed(w);
    clock.set(Instant.parse("2026-12-10T07:30:00Z"));
    f1 = relogin(f1);
    refund(w, f1);
    LocalDate d10 = today();
    assertThat(d10).isEqualTo(d09.plusDays(1));
    assertThat(withdrawPerf(c)).as("退回钱包时不记业绩").isZero();

    clock.set(Instant.parse("2026-12-10T12:00:00Z"));
    FakeTopUp.Callback paid = topUpPaid(w);
    callback.handle(paid.body(), paid.headers());
    long d = diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo());
    f1 = relogin(f1);
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "TopUP 已付")).andExpect(status().isOk());

    clock.set(Instant.parse("2026-12-10T23:30:00Z"));
    BigDecimal ls10 = jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM perf_event WHERE customer_id = ? AND event_type = 'WITHDRAW' AND sales_id = ? AND server_day = ?",
        BigDecimal.class, c, ls.id(), d10);
    assertThat(ls10).as("李四 12-10 出金 −100.00").isEqualByComparingTo("-100.00");
    assertThat(count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND event_type = 'WITHDRAW' AND sales_id = ?", c, zs.id())).as("张三 12-09、12-10 都不变").isZero();
    assertThat(withdrawPerf(c)).isEqualTo(1);
  }

  // ---------------------------------------------------------------- 并发（闸门）

  @Test
  @DisplayName("必测：退回先排队、对账后到（都等出金单的锁）→ 退回成功、对账见到已退回 → 记成\"已退回后又付\"；钱包回到 10,000.00、没有\"状态不一致\"差异")
  void 退回先到对账后到() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("10000.00");
    WithdrawalPayoutOps.View w = paying(c, "6000.00", f1);
    topUpFailed(w);
    topUpPaid(w);
    Who f = f1;
    List<Res> out = race(GATE_WITHDRAWAL, w.id(),
        () -> post("/api/admin/funds/withdrawals/" + w.id() + "/refund", f, Map.of("reason", "TopUP 显示失败")).andReturn(),
        () -> recon.runTopUpPayouts(today()));
    assertThat(out).containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(statusOf(w)).isEqualTo("REFUNDED");
    assertThat(state(c).balance()).isEqualByComparingTo("10000.00");
    assertThat(diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo())).as("对账锁后见到已退回").isNotNull();
    assertThat(diffId("PAYOUT_STATUS_MISMATCH", w.txNo())).isNull();

    // 遗留资金 A 第 1 条（不死锁；并进这条用例、用同一位客户，不多造客户和员工）：两边都排在客户行上。
    // ① 退回钱包（客户行 → 钱包 → 出金单）先排、日对账记差异（客户行 → 出金单 → 插差异，外键锁客户行）后到 → 两个都成功；
    //    变异：对账先锁出金单再锁客户行 → 退回拿到客户行后等出金单、对账等客户行，1213
    WithdrawalPayoutOps.View w2 = paying(c, "6000.00", f1);
    topUpFailed(w2);
    topUpPaid(w2);
    List<Res> byCustomer = race(GATE_CUSTOMER, c,
        () -> post("/api/admin/funds/withdrawals/" + w2.id() + "/refund", f, Map.of("reason", "TopUP 显示失败")).andReturn(),
        () -> recon.runTopUpPayouts(today()));
    assertThat(byCustomer).as("退回先、对账后，同排客户行").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    assertThat(statusOf(w2)).isEqualTo("REFUNDED");
    assertThat(diffId("PAYOUT_PAID_AFTER_REFUND", w2.txNo())).isNotNull();
    // ② 入金回调（客户行 → 钱包）和日对账再记一次这两张单的差异（插差异撞上已有行），两种先后都不死锁
    String address = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, c);
    for (boolean depositFirst : new boolean[] {true, false}) {
      FakeTopUp.Callback cb = TOPUP.deposit("tron", address, "500.00").orElseThrow();
      java.util.concurrent.Callable<Object> dep = () -> callback.handle(cb.body(), cb.headers());
      java.util.concurrent.Callable<Object> rec = () -> recon.runTopUpPayouts(today());
      List<Res> r = depositFirst ? race(GATE_CUSTOMER, c, dep, rec) : race(GATE_CUSTOMER, c, rec, dep);
      assertThat(r).as(depositFirst ? "入金先、对账后" : "对账先、入金后").containsExactly(new Res(200, "OK"), new Res(200, "OK"));
    }
    assertThat(state(c).balance()).as("两笔入金都到账").isEqualByComparingTo("11000.00");
    assertThat(count("SELECT seen_count FROM recon_diff WHERE diff_type = 'PAYOUT_PAID_AFTER_REFUND' AND ref_no = ?", w2.txNo()))
        .as("对账三次都记到同一条差异").isEqualTo(3);
  }

  @Test
  @DisplayName("必测：对账先排队、退回后到 → 对账记\"状态不一致\"，退回锁后再查差异 → 409 被挡、钱不动（变异：退回去掉锁后再查 → 本用例失败）")
  void 对账先到退回后到() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("10000.00");
    WithdrawalPayoutOps.View w = paying(c, "6000.00", f1);
    topUpFailed(w);
    topUpPaid(w);
    Who f = f1;
    List<Res> out = race(GATE_WITHDRAWAL, w.id(),
        () -> recon.runTopUpPayouts(today()),
        () -> post("/api/admin/funds/withdrawals/" + w.id() + "/refund", f, Map.of("reason", "TopUP 显示失败")).andReturn());
    assertThat(out).containsExactly(new Res(200, "OK"), new Res(409, "WITHDRAW_REFUND_BLOCKED"));
    assertThat(statusOf(w)).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
    assertThat(state(c).balance()).as("钱不动：余额（含冻结）").isEqualByComparingTo("10000.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("6000.00");
    assertThat(diffId("PAYOUT_STATUS_MISMATCH", w.txNo())).isNotNull();
  }

  @Test
  @DisplayName("必测：同一差异两个改判同时到（领取人连点两次）→ 一个成功、一个 409；业绩只一条、审计只一条")
  void 改判只能一次() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = paying(c, "100.00", f1);
    topUpFailed(w);
    refund(w, f1);
    FakeTopUp.Callback paid = topUpPaid(w);
    callback.handle(paid.body(), paid.headers());
    long d = diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo());
    Who f = f1;
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    List<Res> out = race(GATE_WITHDRAWAL, w.id(),
        () -> post(BASE + "/" + d + "/rejudge", f, Map.of("reason", "第一次")).andReturn(),
        () -> post(BASE + "/" + d + "/rejudge", f, Map.of("reason", "第二次")).andReturn());
    assertThat(out).containsExactly(new Res(200, "OK"), new Res(409, "WITHDRAWAL_STATE"));
    assertThat(withdrawPerf(c)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '出金改判已完成' AND object_id = ?", String.valueOf(w.id()))).isEqualTo(1);
    assertThat(statusOf(w)).isEqualTo("DONE");
  }

  // ---------------------------------------------------------------- 反例

  @Test
  @DisplayName("退回后普通回调不改状态：已退回的单再来\"失败 / 处理中\"不记差异；资金单普通转换 REFUNDED → DONE 被拒（只有改判能改）"
      + "（变异：转换表放开 REFUNDED → DONE → 本用例失败）")
  void 退回后普通回调不改状态() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = paying(c, "100.00", f1);
    topUpFailed(w);
    refund(w, f1);
    FakeTopUp.Callback again = TOPUP.moveWithdrawal(w.payoutNo(), "processing", null, null);
    callback.handle(again.body(), again.headers());
    assertThat(statusOf(w)).isEqualTo("REFUNDED");
    assertThat(diffs(w.txNo())).isZero();
    assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(txm).execute(s -> funds.transition(w.id(), FundTxStatus.DONE, Audit.Actor.system(), "普通入口")))
        .isInstanceOf(BizException.class);
    assertThat(statusOf(w)).as("普通入口不能把已退回改成已完成").isEqualTo("REFUNDED");
    assertThat(state(c).balance()).isEqualByComparingTo("1000.00");
    assertThat(settles(c)).isZero();
  }

  @Test
  @DisplayName("反例：已完成、已驳回的出金单跑对账不出差异；没有差异的单退回照旧能退")
  void 已完成已驳回不出差异() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    // 已完成
    WithdrawalPayoutOps.View done = paying(c, "100.00", f1);
    FakeTopUp.Callback ok = TOPUP.moveWithdrawal(done.payoutNo(), "completed", "ff" + System.nanoTime(), null);
    callback.handle(ok.body(), ok.headers());
    assertThat(statusOf(done)).isEqualTo("DONE");
    // 已驳回（审批拒绝，没发 TopUP）
    WithdrawalPayoutOps.View rej = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b65-" + System.nanoTime());
    long aid = withdrawals.approvalId(rej.id());
    post("/api/admin/approvals/" + aid + "/claim", f1).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/reject", f1, Map.of("reason", "资料不全")).andExpect(status().isOk());
    // 付款失败、TopUP 也还是失败：没有差异，退回照旧能退
    WithdrawalPayoutOps.View failed = paying(c, "200.00", f1);
    topUpFailed(failed);

    recon.runTopUpPayouts(today());
    assertThat(diffs(done.txNo())).as("已完成不出差异").isZero();
    assertThat(diffs(rej.txNo())).as("已驳回不出差异").isZero();
    assertThat(diffs(failed.txNo())).as("两边都失败不出差异").isZero();
    assertThat(detail(failed, f1).get("refundable").asBoolean()).isTrue();
    refund(failed, f1);
    assertThat(state(c).balance()).isEqualByComparingTo("900.00");
  }

  @Test
  @DisplayName("TG-1 没上线：超时没拿到付款编号的单按单号查不了 → 不判、算没覆盖（任务书 -6 Q6 默认 A）")
  void 没付款编号TG1前不判() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("100.00"), "b65-" + System.nanoTime());
    long aid = withdrawals.approvalId(w.id());
    post("/api/admin/approvals/" + aid + "/claim", f1).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f1).andExpect(status().isOk());
    assertThat(statusOf(w)).isEqualTo(WithdrawalPayoutOps.PAYOUT_UNKNOWN);
    assertThat(withdrawals.get(w.id()).payoutNo()).isNull();
    FakeTopUp.Withdrawal tw = TOPUP.byMerchantRef(w.txNo()).orElseThrow();
    TOPUP.moveWithdrawal(tw.no, "completed", "aa" + System.nanoTime(), null);

    ReconOps.Batch b = recon.runTopUpPayouts(today());
    assertThat(b.covered()).as("查不了的不算覆盖").isLessThan(b.coverageTotal());
    assertThat(diffs(w.txNo())).as("TG-1 前不判").isZero();

  }

  // ---------------------------------------------------------------- #177 复审：已知会死锁的交错（方向待 Amos 定，只在分支 claude/dev-crm-rule15-fix-deadlock-cases，不进主干）

  /** 闸门连接上的一句：SQL + 参数 */
  record Sql(String sql, Object... args) {
  }

  /**
   * 闸门连接先跑 first（拿住第一把锁）→ 发出 request、等它排上队 → 闸门在另一线程接着跑 then、提交。两边都不许出错（死锁、锁超时）：
   * 返回 request 的结果；闸门那边出错直接抛出来
   */
  Res interleave(List<Sql> first, Callable<?> request, List<Sql> then) throws Exception {
    java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
    try (java.sql.Connection gate = app.crm.testsupport.LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      try (java.sql.Statement st = gate.createStatement()) {
        st.execute("SET SESSION innodb_lock_wait_timeout = 20");
      }
      long gateThread = app.crm.testsupport.LockWaits.threadId(gate);
      for (Sql q : first) exec(gate, q);
      java.util.concurrent.Future<?> r = two.submit(request);
      app.crm.testsupport.LockWaits.await(env, gateThread, () -> app.crm.testsupport.LockWaits.waitingAny(env), 1, List.of(r), "请求排在闸门后面");
      java.util.concurrent.Future<?> g = two.submit(() -> {
        for (Sql q : then) exec(gate, q);
        gate.commit();
        return null;
      });
      Throwable gateError = null;
      try {
        g.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } catch (java.util.concurrent.ExecutionException e) {
        gateError = e.getCause();
        gate.rollback();
      }
      Res out = res(r.get(30, java.util.concurrent.TimeUnit.SECONDS));
      assertThat(gateError).as("闸门那边（另一条路径的锁顺序）不许被判死锁 / 锁超时").isNull();
      return out;
    } finally {
      two.shutdownNow();
    }
  }

  static void exec(java.sql.Connection c, Sql q) throws java.sql.SQLException {
    try (java.sql.PreparedStatement ps = c.prepareStatement(q.sql())) {
      for (int i = 0; i < q.args().length; i++) ps.setObject(i + 1, q.args()[i]);
      ps.execute();
    }
  }

  static final String LOCK_CUSTOMER = "SELECT id FROM customer WHERE id=? FOR UPDATE";
  static final String LOCK_WALLET = "SELECT id FROM wallet WHERE customer_id=? AND kind='MAIN' FOR UPDATE";
  /** WithdrawalRepo#lockOpenByCustomer 原样（B-0 #181 起 FORCE INDEX 走 idx_fund_tx_customer_type_status，只锁这位客户未完成的出金单） */
  static final String LOCK_OPEN_WITHDRAWALS = "SELECT f.id FROM fund_tx f FORCE INDEX (idx_fund_tx_customer_type_status) WHERE f.customer_id=? AND f.type='WITHDRAW' AND f.status IN ('PENDING','WAIT_PAYMENT') ORDER BY f.id FOR UPDATE OF f";
  static final String COUNT_REVERSED = "SELECT COUNT(*) FROM recon_diff d WHERE d.customer_id=? AND d.diff_type='TOPUP_REVERSED' AND d.status<>'DONE' FOR SHARE OF d";
  static final String COUNT_ORPHAN = "SELECT COUNT(*) FROM recon_diff d WHERE d.customer_id=? AND d.diff_type IN ('RESTORE_ORPHAN_PAYOUT','RESTORE_ORPHAN_DEPOSIT','RESTORE_ORPHAN_DEAL') AND d.status<>'DONE' FOR SHARE OF d";

  /** 退回钱包后 TopUP 又付了：差异已记、F1 已领取；返回 {出金单, 差异 id} */
  record Paid(WithdrawalPayoutOps.View w, long diff) {
  }

  /**
   * #145 残留行：四个"已知死锁"用例共用一位客户、一位财务（入金、出金写只增的流水 / 业绩事件，客户和资金单删不掉；员工有审批步骤，也删不掉）。
   * 每个用例照旧各开一张新的出金单走自己的交错，客户只多扣一次 100。
   */
  static Long deadlockCustomer;
  static Who deadlockF1;

  long deadlockCustomer() {
    if (deadlockCustomer == null) {
      // 钱直接记进钱包（带流水，不走入金回调）：少留一张入金单
      long c = customer(null);
      new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(st -> wallet.credit(c, Wallets.MAIN, new BigDecimal("1000.00"), null));
      deadlockCustomer = c;
    }
    return deadlockCustomer;
  }

  /** 会话也共用：同一个 2FA 码在一个时间窗里只认一次，重新登录会被拒 */
  Who deadlockF1() throws Exception {
    if (deadlockF1 == null) deadlockF1 = who("fn", "财务F1");
    return deadlockF1;
  }

  Paid paidAfterRefund(long c, Who f1) throws Exception {
    WithdrawalPayoutOps.View w = paying(c, "100.00", f1);
    topUpFailed(w);
    refund(w, f1);
    FakeTopUp.Callback paid = topUpPaid(w);
    callback.handle(paid.body(), paid.headers());
    long d = diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo());
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    return new Paid(w, d);
  }

  @Test
  @DisplayName("已知死锁 🔴A / E1：出金改判 vs 扣回监听器（客户行 → 冲正差异 FOR SHARE → 钱包 → 锁未完成出金单）——新顺序卡在差异共享锁、旧顺序卡在扫出金单")
  void 已知死锁_出金改判对扣回监听器() throws Exception {
    Who f1 = deadlockF1();
    long c = deadlockCustomer();
    Paid p = paidAfterRefund(c, f1);
    Res r = interleave(List.of(new Sql(LOCK_CUSTOMER, c)), () -> post(BASE + "/" + p.diff() + "/rejudge", f1, Map.of("reason", "核对")).andReturn(),
        List.of(new Sql(COUNT_REVERSED, c), new Sql(LOCK_WALLET, c), new Sql(LOCK_OPEN_WITHDRAWALS, c)));
    assertThat(r).isEqualTo(new Res(200, "OK"));
    assertThat(statusOf(p.w())).isEqualTo("DONE");
  }

  @Test
  @DisplayName("已知死锁 🔴A / E5：出金改判 vs 恢复后孤儿差异导入加限制（客户行 → 孤儿差异 FOR SHARE → 锁未完成出金单）；E5 去掉 FOR SHARE 的 staging 现状同样死锁")
  void 已知死锁_出金改判对导入加限制() throws Exception {
    Who f1 = deadlockF1();
    long c = deadlockCustomer();
    Paid p = paidAfterRefund(c, f1);
    Res r = interleave(List.of(new Sql(LOCK_CUSTOMER, c)), () -> post(BASE + "/" + p.diff() + "/rejudge", f1, Map.of("reason", "核对")).andReturn(),
        List.of(new Sql(COUNT_ORPHAN, c), new Sql(LOCK_OPEN_WITHDRAWALS, c)));
    assertThat(r).isEqualTo(new Res(200, "OK"));
  }

  @Test
  @DisplayName("已知死锁 🔴B：出金改判（新顺序：差异 → 出金单）vs TopUP 回调 / 对账记差异（出金单 → INSERT … ON DUPLICATE KEY UPDATE 同一条差异）")
  void 已知死锁_出金改判对回调记差异() throws Exception {
    Who f1 = deadlockF1();
    long c = deadlockCustomer();
    Paid p = paidAfterRefund(c, f1);
    Res r = interleave(List.of(new Sql(GATE_WITHDRAWAL, p.w().id())),
        () -> post(BASE + "/" + p.diff() + "/rejudge", f1, Map.of("reason", "核对")).andReturn(),
        // recordPaidAfterRefund 原样：同一个唯一键（服务器日、对账方、类型、单号）→ 撞上已有那条差异、改它
        List.of(new Sql("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, fund_tx_id, status, found_at_utc, last_seen_at_utc, seen_count)"
            + " VALUES (?, 'TOPUP', 'PAYOUT_PAID_AFTER_REFUND', ?, ?, ?, 'OPEN', NOW(3), NOW(3), 1)"
            + " ON DUPLICATE KEY UPDATE last_seen_at_utc = NOW(3), seen_count = seen_count + 1",
            jdbc.queryForObject("SELECT server_day FROM recon_diff WHERE id = ?", java.sql.Date.class, p.diff()), p.w().txNo(), c, p.w().id())));
    assertThat(r).isEqualTo(new Res(200, "OK"));
  }

  @Test
  @DisplayName("已知死锁 E3：TopUP 回\"已付款\"（applyPayout：钱包 → 出金单 → 记差异，插入的外键给客户行加共享锁）vs 扣回监听器（客户行 → 差异 → 钱包 → 锁未完成出金单）")
  void 已知死锁_回调记差异对扣回监听器() throws Exception {
    Who f1 = deadlockF1();
    long c = deadlockCustomer();
    WithdrawalPayoutOps.View w = paying(c, "100.00", f1);
    topUpFailed(w);
    refund(w, f1);
    FakeTopUp.Callback paid = topUpPaid(w);
    // 闸门先只拿客户行：回调拿到钱包、出金单后插差异，外键等客户行；闸门再按监听器的顺序数差异 → 等钱包
    Res r = interleave(List.of(new Sql(LOCK_CUSTOMER, c)), () -> {
      callback.handle(paid.body(), paid.headers());
      return null;
    }, List.of(new Sql(COUNT_REVERSED, c), new Sql(LOCK_WALLET, c), new Sql(LOCK_OPEN_WITHDRAWALS, c)));
    assertThat(r).isEqualTo(new Res(200, "OK"));
    assertThat(diffId("PAYOUT_PAID_AFTER_REFUND", w.txNo())).isNotNull();
  }
}
