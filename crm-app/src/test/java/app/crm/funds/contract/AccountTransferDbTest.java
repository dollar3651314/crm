package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.WalletOps;
import app.crm.funds.transfer.TransferService;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/** B3-6 自己的证明：主流程、两段拒绝、状态不明、欠款、并发、后台/门户读。 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-account-transfer-db"})
@ActiveProfiles("test")
@Import(AccountTransferContractSupport.Config.class)
class AccountTransferDbTest extends AccountTransferContractSupport {
  @org.springframework.beans.factory.annotation.Autowired TransferService transfers;
  @org.springframework.beans.factory.annotation.Autowired AdjustmentOps adjustments;
  @org.springframework.beans.factory.annotation.Autowired ApprovalCenter center;
  @org.springframework.beans.factory.annotation.Autowired List<TodoSource> todoSources;
  @Test
  @DisplayName("AC-06-05 账号互转成功：父单 DONE、两段 DONE、第二段结算冻结、钱包流水 3 条、E-16 1 条")
  void ac0605BothLegsDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    int mark = ledger(c).size();
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.DONE);
    assertThat(children(v.parent().id())).hasSize(2)
        .allMatch(x -> "DONE".equals(x.get("status")));
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("CREDIT", "FREEZE", "SETTLE");
    assertThat(notices(c, "E-16")).hasSize(1);
    assertThat(perfEvents(c)).isZero();
    assertThat(mt5.balanceOf(a)).isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(b)).isEqualByComparingTo("100.00");
  }

  @Test
  @DisplayName("AC-06-10 第一段明确拒绝：父单 FAILED、只有一张子单、钱包不动、E-16 1 条")
  void ac0610FirstLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.REFUSED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.FAILED);
    assertThat(children(v.parent().id())).hasSize(1);
    assertThat(children(v.parent().id()).get(0).get("status")).isEqualTo("FAILED");
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @Test
  @DisplayName("AC-06-11 第二段明确拒绝：父单 PARTIAL、钱包 100、冻结释放、E-16 1 条")
  void ac0611SecondLegRefused() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(b, ContractMt5Fake.Mode.REFUSED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PARTIAL);
    assertThat(children(v.parent().id())).hasSize(2);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("FAILED");
    assertWallet(c, "1100.00", "0.00", "1100.00", "0.00");
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @org.springframework.beans.factory.annotation.Autowired
  app.crm.funds.api.FundsHealth health;

  @Test
  @DisplayName("AC-06-54 第二段不明：父单处理中、冻结不动；查到成交后父单 DONE、结算、E-16")
  void ac0654SecondLegUnknownThenFound() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(b, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PROCESSING);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("UNKNOWN");
    assertWallet(c, "1100.00", "100.00", "1000.00", "0.00");
    // B6-7 钱包核对（7.5）：第 2 段状态不明，冻着的 100.00 算在第 2 段子单上，对得上
    assertThat(health.checkCustomer(c).mismatches()).isEmpty();
    mt5.reveal(b);
    rounds();
    assertThat(view(c, v.parent().id()).parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(health.checkCustomer(c).mismatches()).isEmpty();
    assertThat(notices(c, "E-16")).hasSize(1);
  }

  @Test
  @DisplayName("AC-06-63 第一段完成时已有欠款：credit 先还 30，父单部分完成·已归还欠款，不再 freeze，E-42")
  void ac0663DebtArrivesBeforeFirstLegDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    rounds();
    assertThat(view(c, v.parent().id()).parent().status()).isEqualTo(FundTxStatus.PROCESSING);
    claw(c, "1030.00");
    assertWallet(c, "0.00", "0.00", "0.00", "30.00");
    int mark = ledger(c).size();
    mt5.reveal(a);
    rounds();
    v = view(c, v.parent().id());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PARTIAL_DEBT_REPAID);
    assertThat(children(v.parent().id())).hasSize(2);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("FAILED");
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("REPAY", "CREDIT");
    assertThat(counting.freezesOf(c)).isEmpty();
    assertThat(notices(c, "E-42")).hasSize(1);
    assertThat(notices(c, "E-16")).isEmpty();
  }

  @Test
  @DisplayName("AC-06-64 无欠款扣回后互转：余额 100、扣回后钱包 100，两段完成")
  void ac0664ClawWithoutDebt() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    claw(c, "1000.00");
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
  }

  @Test
  @DisplayName("AC-06-52 只能自己的账号：别人账号 404，不建单")
  void ac0652NotOwnAccounts() {
    long c = customer("1000.00");
    long other = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(other, "0.00", "0.00");
    long before = fundTxCount(c);
    assertRejected(() -> ops.submit(c, a, b, m("100.00"), rid()), 404, "NOT_OWN_ACCOUNT", "只能在自己的账号");
    assertRejected(() -> ops.submit(c, b, a, m("100.00"), rid()), 404, "NOT_OWN_ACCOUNT", "只能在自己的账号");
    assertRejected(() -> ops.submit(c, a, a, m("100.00"), rid()), 400, "SAME_ACCOUNT", "同一个账号");
    assertThat(fundTxCount(c)).isEqualTo(before);
  }

  @Test
  @DisplayName("E-43（B6-10）互转第 2 段按单号找到但金额不一致（100.00 / 90.00）：子单转待人工、冻结不变，提醒邮箱『资金单状态不明』那一类收到一封高级提醒；再跑几轮不重发")
  void e43SecondLegAmountMismatchAlerts() {
    String to = "b610-at-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('UNK', ?, UTC_TIMESTAMP(3))", to);
    try {
      long c = customer("1000.00");
      long a = account(c, "500.00", "300.00");
      long b = account(c, "0.00", "0.00");
      mt5.next(b, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
      AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
      mt5.tamper(b, "90.00");
      mt5.reveal(b);
      rounds();
      assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("MANUAL");
      long childId = ((Number) children(v.parent().id()).get(1).get("id")).longValue();
      String childNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, childId);
      // 只数这张子单的信（一轮会处理库里所有状态不明的单）
      List<java.util.Map<String, Object>> mails = jdbc.queryForList("SELECT kind, subject FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", to, "%" + childNo + "%");
      assertThat(mails).hasSize(1);
      assertThat(mails.get(0).get("kind")).isEqualTo("FUND_ALERT");
      assertThat((String) mails.get(0).get("subject")).contains("划转金额不一致 100.00 / 90.00");
      rounds();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, to, "%" + childNo + "%")).as("不重发").isEqualTo(1);
    } finally {
      jdbc.update("DELETE FROM alert_recipient WHERE email = ?", to);
    }
  }

  @Test
  @DisplayName("AC-06-57 有欠款提交 409；同一请求编号内容不同 409")
  void ac0657DebtAndRequestMismatch() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    claw(c, "1010.00");
    assertRejected(() -> ops.submit(c, a, b, m("50.00"), rid()), 409, "DEBT_OUTSTANDING", "欠款");
    long c2 = customer("1000.00");
    long a2 = account(c2, "500.00", "300.00");
    long b2 = account(c2, "0.00", "0.00");
    String req = "mismatch-" + UUID.randomUUID();
    ops.submit(c2, a2, b2, m("10.00"), req);
    assertRejected(() -> ops.submit(c2, a2, b2, m("20.00"), req), 409, "REQUEST_ID_USED", "请求编号");
  }

  @Test
  @DisplayName("AC-06-05 同一请求编号 8 线程并发 5 轮：只一张父单、只发第一段一次")
  void sameRequestConcurrent() throws Exception {
    for (int round = 0; round < 5; round++) {
      long c = customer("1000.00");
      long a = account(c, "500.00", "300.00");
      long b = account(c, "0.00", "0.00");
      mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
      String req = "concurrent-" + UUID.randomUUID();
      int threads = 8;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        fs.add(pool.submit(() -> {
          start.await();
          try { ops.submit(c, a, b, m("10.00"), req); } catch (RuntimeException ignored) { }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : fs) f.get();
      pool.shutdown();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req))
          .as("父单只一张").isEqualTo(1);
      assertThat(mt5.sendsTo(a)).as("第一段只发一次").hasSize(1);
      assertThat(children(view(c, jdbc.queryForObject("SELECT id FROM fund_tx WHERE customer_id=? AND request_id=?", Long.class, c, req)).parent().id()))
          .as("子单只一张").hasSize(1);
    }
  }

  @Test
  @DisplayName("B3-6 互转子单 MANUAL：钱包 ↔ MT5 的标完成 / 标失败入口不接互转子单，409，钱包、单、审计、财务待办都不动（互转子单的人工处理走 AccountTransferService，crm-transfer-child-manual#1，见 TransferChildManualDbTest）")
  void manualChildIsNotSupported() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(b, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    long childId = ((Number) children(v.parent().id()).get(1).get("id")).longValue();
    jdbc.update("UPDATE fund_tx SET status='MANUAL' WHERE id=?", childId);

    AdminContext staff = new AdminContext(1L, "财务", "finance@example.test", "sa",
        Set.of("ZJ-01", "ZJ-04"), "127.0.0.1", "x", false, "ALL");
    String parentBefore = jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, v.parent().id());
    String childBefore = jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, childId);
    long auditsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?",
        Long.class, String.valueOf(childId));
    long todoBefore = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET') AND status='MANUAL'", Long.class);
    TodoSource fundManual = todoSources.stream().filter(x -> "FUND_MANUAL".equals(x.source())).findFirst().orElseThrow();
    List<String> todoTitlesBefore = fundManual.items(staff).stream().map(TodoItem::titleZh).toList();

    assertRejected(() -> transfers.markDone(staff, childId, "确认到账"), 409, "NOT_SUPPORTED", "互转子单请按互转子单处理");
    assertRejected(() -> transfers.markFailed(staff, childId, "确认失败"), 409, "NOT_SUPPORTED", "互转子单请按互转子单处理");

    assertWallet(c, "1100.00", "100.00", "1000.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, v.parent().id())).isEqualTo(parentBefore);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, childId)).isEqualTo(childBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?",
        Long.class, String.valueOf(childId))).isEqualTo(auditsBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET') AND status='MANUAL'", Long.class))
        .isEqualTo(todoBefore);
    assertThat(fundManual.items(staff).stream().map(TodoItem::titleZh).toList()).as("财务待办文案不含这张").isEqualTo(todoTitlesBefore);
  }

  @Test
  @DisplayName("B3-6 后台列表能看到父单和子单，详情带 children；门户记录只返回父单一行")
  void adminListAndPortalHistory() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    AccountTransferOps.View v = ops.submit(c, a, b, m("10.00"), rid());
    assertThat(v.parent().type().name()).isEqualTo("TRANSFER_PARENT");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='TRANSFER_CHILD'", Long.class, c))
        .isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='TRANSFER_PARENT'", Long.class, c))
        .isEqualTo(1);
    Map<String, Object> row = jdbc.queryForMap("SELECT to_login, leg FROM fund_tx WHERE id=?", v.parent().id());
    assertThat(((Number) row.get("to_login")).longValue()).isEqualTo(b);
    assertThat(row.get("leg")).isNull();
    List<Map<String, Object>> history = transfers.history(c);
    assertThat(history).as("门户最近记录只显示父单一行").hasSize(1);
    assertThat(history.get(0).get("type")).isEqualTo("TRANSFER_PARENT");
    assertThat(((Number) history.get(0).get("toLogin")).longValue()).isEqualTo(b);

    AdminContext staff = new AdminContext(1L, "财务", "finance@example.test", "sa",
        Set.of("ZJ-01", "ZJ-04"), "127.0.0.1", "x", false, "ALL");
    var page = transfers.list(staff, 50, null);
    assertThat(page.items().stream().filter(x -> ((Number) x.get("customerId")).longValue() == c).count())
        .as("后台列表父单和两张子单都在").isEqualTo(3);
    Map<String, Object> detail = transfers.detail(staff, v.parent().id());
    assertThat(detail.get("type")).isEqualTo("TRANSFER_PARENT");
    assertThat((List<?>) detail.get("children")).hasSize(2);
  }

  private Reviewer staff(String name) {
    String email = "acctb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, "127.0.0.1");
  }

  private AdminContext adjCtx(Reviewer r) {
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
  }

  private long adjustmentApprovalId(long fundTxId) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(fundTxId));
  }

  /** AC-06-63/64 的扣回：走真实调账发起 + F2 审批通过，不再直接调 WalletOps.claw。 */
  private void clawByAdjustment(long customerId, String amount) {
    Reviewer f1 = staff("调账 F1");
    Reviewer f2 = staff("调账 F2");
    String ref = "acctb-claw-" + UUID.randomUUID();
    // 第 6 批 B6-3 起只有领取人能从差异发起扣回：差异建成 F1 已领取
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, party_amount, status, claimed_by, claimed_at_utc,"
            + " found_at_utc, last_seen_at_utc, seen_count) VALUES (CURDATE(), 'TOPUP', 'TOPUP_REVERSED', ?, ?, ?, ?, 'PROCESSING', ?, NOW(3), NOW(3), NOW(3), 1)",
        ref, customerId, m(amount), m(amount), f1.staffId());
    long diff = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    long id = adjustments.createForCustomer(adjCtx(f1), customerId, AdjustmentOps.SUBTRACT, m(amount),
        AdjustmentOps.CLAWBACK, diff, "互转前扣回");
    long aid = adjustmentApprovalId(id);
    tx(() -> { center.claim(f2, aid); center.approve(f2, aid); return null; });
  }

  @Test
  @DisplayName("AC-06-63 经调账审批扣回 1030：第一段完成先还 30，父单部分完成·已归还欠款，不再 freeze，E-42")
  void ac0663AdjustmentClawbackBeforeFirstLegDone() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    rounds();
    assertThat(view(c, v.parent().id()).parent().status()).isEqualTo(FundTxStatus.PROCESSING);
    clawByAdjustment(c, "1030.00");
    assertWallet(c, "0.00", "0.00", "0.00", "30.00");
    int mark = ledger(c).size();
    mt5.reveal(a);
    rounds();
    v = view(c, v.parent().id());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.PARTIAL_DEBT_REPAID);
    assertThat(children(v.parent().id())).hasSize(2);
    assertThat(children(v.parent().id()).get(1).get("status")).isEqualTo("FAILED");
    assertWallet(c, "70.00", "0.00", "70.00", "0.00");
    assertThat(ledgerKindsFrom(c, mark)).containsExactly("REPAY", "CREDIT");
    assertThat(counting.freezesOf(c)).isEmpty();
    assertThat(notices(c, "E-42")).hasSize(1);
    assertThat(notices(c, "E-16")).isEmpty();
  }

  @Test
  @DisplayName("AC-06-64 经调账审批扣回 1000 后互转：余额 0，两段完成，钱包仍 0")
  void ac0664AdjustmentClawWithoutDebt() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    clawByAdjustment(c, "1000.00");
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    assertThat(v.parent().status()).isEqualTo(FundTxStatus.DONE);
    assertWallet(c, "0.00", "0.00", "0.00", "0.00");
  }

}
