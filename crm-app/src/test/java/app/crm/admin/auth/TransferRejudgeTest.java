package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.docno.DocNo;
import app.crm.common.docno.DocNoAllocator;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-6 划转"MT5 有、crm 没完成"的差异页处理（任务书 -4 B6-6；AC-06-07、AC-06-53）：标了失败的划转单 MT5 那边又出现了 →
 * 领取 → 改判完成（单子已失败 → 已完成，不动钱）→ 钱包 → MT5 从主钱包扣回（扣回类调账）、MT5 → 钱包补加（补加类调账 ADD_BACK，只能加、必须关联改判过的差异）→
 * 审批通过 → 钱不多不少、差异已处理。划转单、差异直接造（MT5 一端和日对账的造法见 {@code TransferReconDbTest}）。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b66-transfer-rejudge")
class TransferRejudgeTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/recon/diffs";
  static final String ADJ = "/api/admin/funds/adjustments";
  private static final AtomicLong LOGINS = new AtomicLong(66_000_000L + Math.floorMod(System.nanoTime(), 3_000_000L));

  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired ReconDiffs diffs;
  @Autowired DocNoAllocator docNo;
  @Autowired PlatformTransactionManager txm;

  long customer(String main) {
    String email = "b66-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    new TransactionTemplate(txm).executeWithoutResult(s -> wallet.credit(id, Wallets.MAIN, new BigDecimal(main), null));
    return id;
  }

  String customerNo(long c) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
  }

  /** 一张已失败的划转单（钱包 → MT5 的 unfrozen = true 表示日对账已解冻退回）；返回单号 */
  String failedTransfer(long c, String type, String amount, boolean unfrozen) {
    LocalDate day = ServerTime.serverDay(clock.instant());
    String no = docNo.next("WALLET_TO_MT5".equals(type) ? DocNo.Type.W2M : DocNo.Type.M2W, day);
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, created_at, updated_at, unfrozen_at_utc) VALUES (?, ?, 'FAILED', ?, ?, ?, ?, ?, ?)",
        no, type, c, LOGINS.getAndIncrement(), new BigDecimal(amount), now, now, unfrozen ? now : null);
    return no;
  }

  long fundTxId(String no) {
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  /** 日对账记的"MT5 有、crm 没完成"（同 Mt5ReconService 的记法：crm 金额 = 单子金额，对方金额按 crm 方向换成正数） */
  long notDoneDiff(long c, String no, String amount) {
    BigDecimal a = new BigDecimal(amount);
    diffs.record(new ReconDiffs.NewDiff(ServerTime.serverDay(clock.instant()), ReconDiffs.PARTY_MT5, ReconDiffs.CRM_NOT_DONE, no, c, fundTxId(no), a, a, amount,
        "MT5 有 CRM#" + no + " 的成交，crm 这张单是 FAILED，不是完成", null, null, null));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ? AND diff_type = 'CRM_NOT_DONE'", Long.class, no);
  }

  JsonNode row(String no, Who f) throws Exception {
    return getOk(BASE + "?q=" + no, f).get("items").get(0);
  }

  long approveAdjustment(long adj, Who approver) throws Exception {
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", approver).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", approver).andExpect(status().isOk());
    return aid;
  }

  BigDecimal balance(long c) {
    return jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, c);
  }

  long adjAudits() {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = '发起调账'");
  }

  long adjustments() {
    return count("SELECT COUNT(*) FROM fund_tx WHERE type = 'ADJUSTMENT'");
  }

  long rejudgeAudits() {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = '划转改判完成'");
  }

  @Test
  @DisplayName("AC-06-07 钱包 → MT5 标失败、日对账已解冻退回，MT5 又出现这笔：领取 → 改判完成（没改判不能扣回、别人不能改判）→ 主钱包扣回 30 → 审批通过：钱包 70、差异已处理（扣回）")
  void AC_06_07_钱包到MT5改判完成扣回() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("100.00");
    String no = failedTransfer(c, "WALLET_TO_MT5", "30.00", true);
    long d = notDoneDiff(c, no, "30.00");

    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    assertThat(row(no, f1).get("actions").toString()).contains("rejudge").doesNotContain("clawback").doesNotContain("addBack");
    long audits1 = adjAudits();
    long adj1 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("30.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "没改判先扣")).andExpect(status().is(409)).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits1);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj1);
    long audits12 = rejudgeAudits();
    String status12 = jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no);
    post(BASE + "/" + d + "/rejudge", f2, Map.of("reason", "x")).andExpect(status().is(409)).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(rejudgeAudits()).as("被拒不记审计").isEqualTo(audits12);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).as("划转单不动").isEqualTo(status12);
    long audits13 = rejudgeAudits();
    String status13 = jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no);
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", " ")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(rejudgeAudits()).as("被拒不记审计").isEqualTo(audits13);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).as("划转单不动").isEqualTo(status13);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).isEqualTo("FAILED");

    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "MT5 成交 70000123")).andExpect(status().isOk())
        .andExpect(jsonPath("$.transferStatus").value("DONE")).andExpect(jsonPath("$.next").value("clawback"));
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).as("划转单已完成").isEqualTo("DONE");
    assertThat(balance(c)).as("改判不动钱").isEqualByComparingTo("100.00");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '划转改判完成' AND object_id = ? AND high_risk = 1", String.valueOf(fundTxId(no)))).isEqualTo(1);
    assertThat(row(no, f1).get("actions").toString()).contains("clawback").doesNotContain("rejudge").doesNotContain("addBack");
    long audits14 = rejudgeAudits();
    String status14 = jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no);
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "再改一次")).andExpect(status().is(409)).andExpect(jsonPath("$.code").value("TRANSFER_STATE"));
    assertThat(rejudgeAudits()).as("被拒不记审计").isEqualTo(audits14);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).as("划转单不动").isEqualTo(status14);

    // 钱包 → MT5 的单不能补加；金额要等于单子金额
    long audits2 = adjAudits();
    long adj2 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"),
        "source", "ADD_BACK", "reconDiffId", d, "reason", "补加")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits2);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj2);
    long audits3 = adjAudits();
    long adj3 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("20.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "少扣")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits3);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj3);
    long adj = body(post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("30.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "MT5 又出现这笔，扣回")).andExpect(status().isOk())).get("id").asLong();
    approveAdjustment(adj, f2);

    assertThat(balance(c)).as("扣回 30：钱只退了一次").isEqualByComparingTo("70.00");
    assertThat(jdbc.queryForMap("SELECT status, handle_method FROM recon_diff WHERE id = ?", d)).containsEntry("status", "DONE").containsEntry("handle_method", "CLAWBACK");
  }

  @Test
  @DisplayName("AC-06-53 MT5 → 钱包标失败（钱没进钱包）、MT5 其实扣了：改判完成 → 补加调账（只能加、要关联改判过的差异、金额 = 单子金额、不能扣回）→ 审批通过：钱包 +30、差异已处理（补加）")
  void AC_06_53_MT5到钱包改判完成补加() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("100.00");
    String no = failedTransfer(c, "MT5_TO_WALLET", "30.00", false);
    long d = notDoneDiff(c, no, "30.00");
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    long audits4 = adjAudits();
    long adj4 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"),
        "source", "ADD_BACK", "reconDiffId", d, "reason", "没改判先补")).andExpect(status().is(409)).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits4);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj4);

    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "MT5 成交 70000124")).andExpect(status().isOk()).andExpect(jsonPath("$.next").value("addBack"));
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).isEqualTo("DONE");
    assertThat(row(no, f1).get("actions").toString()).contains("addBack").doesNotContain("clawback");

    long audits5 = adjAudits();
    long adj5 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("30.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits5);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj5);
    long audits6 = adjAudits();
    long adj6 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("30.00"),
        "source", "ADD_BACK", "reconDiffId", d, "reason", "补加只能加")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("DIRECTION_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits6);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj6);
    long audits7 = adjAudits();
    long adj7 = adjustments();
    post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "COMMISSION", "direction", "ADD", "amount", new BigDecimal("30.00"),
        "source", "ADD_BACK", "reconDiffId", d, "reason", "佣金钱包")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("DIFF_WALLET"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits7);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj7);
    long adj = body(post(ADJ, f1, Map.of("customerNo", customerNo(c), "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"),
        "source", "ADD_BACK", "reconDiffId", d, "reason", "MT5 已扣、钱包没进，补加")).andExpect(status().isOk())).get("id").asLong();
    assertThat(jdbc.queryForObject("SELECT adj_source FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("ADD_BACK");
    approveAdjustment(adj, f2);

    assertThat(balance(c)).isEqualByComparingTo("130.00");
    assertThat(jdbc.queryForMap("SELECT status, handle_method FROM recon_diff WHERE id = ?", d)).containsEntry("status", "DONE").containsEntry("handle_method", "ADD_BACK");
    assertThat(getOk(ADJ + "?source=ADD_BACK", f1).get("items").toString()).contains(jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, adj));
  }

  @Test
  @DisplayName("补加反例：不关联差异 → 400；关联的不是划转\"crm 没完成\"差异 → 400；普通调账仍不能关联差异；扣回仍不能加钱")
  void addBackNegatives() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("100.00");
    String no = customerNo(c);
    long audits8 = adjAudits();
    long adj8 = adjustments();
    post(ADJ, f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"), "source", "ADD_BACK", "reason", "x")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("DIFF_REQUIRED"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits8);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj8);
    diffs.record(new ReconDiffs.NewDiff(ServerTime.serverDay(clock.instant()), ReconDiffs.PARTY_MT5, ReconDiffs.MT5_NON_CRM_BALANCE, "b66-" + System.nanoTime(), c, null,
        null, new BigDecimal("30.00"), "30.0", "MT5 后台直接改余额", null, null, null));
    long other = jdbc.queryForObject("SELECT MAX(id) FROM recon_diff WHERE customer_id = ? AND diff_type = 'MT5_NON_CRM_BALANCE'", Long.class, c);
    post(BASE + "/" + other + "/claim", f1).andExpect(status().isOk());
    long audits9 = adjAudits();
    long adj9 = adjustments();
    post(ADJ, f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"), "source", "ADD_BACK",
        "reconDiffId", other, "reason", "x")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits9);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj9);
    long audits10 = adjAudits();
    long adj10 = adjustments();
    post(ADJ, f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"), "source", "NORMAL",
        "reconDiffId", other, "reason", "x")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("SOURCE_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits10);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj10);
    long audits11 = adjAudits();
    long adj11 = adjustments();
    post(ADJ, f1, Map.of("customerNo", no, "walletKind", "MAIN", "direction", "ADD", "amount", new BigDecimal("30.00"), "source", "CLAWBACK",
        "reconDiffId", other, "reason", "x")).andExpect(status().is(400)).andExpect(jsonPath("$.code").value("DIRECTION_INVALID"));
    assertThat(adjAudits()).as("被拒不记审计").isEqualTo(audits11);
    assertThat(adjustments()).as("被拒不建调账单").isEqualTo(adj11);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).isZero();
  }

  @Test
  @DisplayName("钱包 → MT5 的单还冻着（日对账还没解冻）→ 改判 409，单子、钱包、差异都不动（还冻着的由日对账查到后自己结算）")
  void stillFrozenCannotRejudge() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("100.00");
    String no = failedTransfer(c, "WALLET_TO_MT5", "30.00", false);
    long d = notDoneDiff(c, no, "30.00");
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    long audits15 = rejudgeAudits();
    String status15 = jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no);
    post(BASE + "/" + d + "/rejudge", f1, Map.of("reason", "MT5 有")).andExpect(status().is(409)).andExpect(jsonPath("$.code").value("TRANSFER_FROZEN"));
    assertThat(rejudgeAudits()).as("被拒不记审计").isEqualTo(audits15);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).as("划转单不动").isEqualTo(status15);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE tx_no = ?", String.class, no)).isEqualTo("FAILED");
    assertThat(jdbc.queryForObject("SELECT handle_method FROM recon_diff WHERE id = ?", String.class, d)).isNull();
  }
}
