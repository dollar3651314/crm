package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.SettlementOps;
import app.crm.rebate.internal.CommissionWithdrawalRepo;
import app.crm.rebate.internal.CommissionWithdrawalService;
import app.crm.risk.internal.RiskRestrictionService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B5-8 冻结佣金（W⑰-1 主路径；任务书 -6 B5-8，说明书 R-17-01～07、R-11-15、R-11-16，38 的 F18，技术方案 7.1 第 7 步）。
 * 造数沿用契约 E / F：budi（上级 C）两笔 1.00 手 → 日结后 C 的佣金钱包 12.00。年份往后挪，和别的日结用例的日子错开。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b58-freeze"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionFreezeDbTest extends CommissionCalcContractSupport {
  @Autowired
  SettlementOps settle;
  @Autowired
  CommissionWithdrawalService withdrawals;
  @Autowired
  RiskRestrictionService risk;
  @Autowired
  ApprovalCenter center;
  @Autowired
  PlatformTransactionManager txm;
  /** 存量 #10（crm-gap-insert-legacy#1）：在"建佣金入账资金单"这一步模拟死锁 / 等锁超时；平时原样调真的 */
  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  app.crm.funds.api.FundTxService fundTx;

  /** 和 CommissionWithdrawalDbTest（50～89 年）、SettlementContractTest（3～42 年）错开 */
  static final int YEARS = 100 + (int) (SEQ.get() / 1000 % 40);
  LocalDate day;
  Reviewer f1;
  long r1;

  @BeforeEach
  void settled() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(6)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo("12.00");
    f1 = finance("F1");
    r1 = staff("R1");
  }

  // ------------------------------------------------------------------ 工具

  long staff(String name) {
    String email = "b58-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1",
        email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
  }

  Reviewer finance(String name) {
    long id = staff(name);
    return new Reviewer(id, name, name + "@example.test", false, Set.of(Reviewer.VIEW_PERM, "SP-07"), null, "127.0.0.1");
  }

  AdminContext ctx(long staffId, String... perms) {
    return new AdminContext(staffId, "R1", "r1@example.test", null, Set.of(perms), "127.0.0.1", "hash", false, "ALL");
  }

  String customerNo(long customer) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customer);
  }

  BigDecimal[] wallet(long customer) {
    List<Map<String, Object>> r = jdbc.queryForList("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'", customer);
    if (r.isEmpty()) return new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
    return new BigDecimal[] {(BigDecimal) r.get(0).get("balance"), (BigDecimal) r.get(0).get("frozen"), (BigDecimal) r.get(0).get("debt")};
  }

  String approvalStatus(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT status FROM approval WHERE type = 'CWD' AND ref_id = ?", String.class, String.valueOf(r.id()));
  }

  long approvalOf(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'CWD' AND ref_id = ?", Long.class, String.valueOf(r.id()));
  }

  long freeze(long customer) {
    return ((Number) risk.add(ctx(r1, "FY-06"), customerNo(customer), "COMMISSION_FREEZE", "疑似刷单，核查中", true).get("id")).longValue();
  }

  void tx(Runnable r) {
    new TransactionTemplate(txm).executeWithoutResult(s -> r.run());
  }

  String code(Runnable r) {
    try {
      r.run();
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  /** budi 在 day + n 天成交一笔 1.00 手，第二天 00:20 日结那天；返回那天 */
  LocalDate tradeAndSettle(int n) {
    clock.set(now.plus(Duration.ofDays(n)));
    fixture.cursorAt(clock.instant().minus(Duration.ofMinutes(30)));
    out(w.budi, clock.instant().minusSeconds(100), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    LocalDate d = ServerTime.serverDay(clock.instant());
    clock.set(ServerTime.toUtc(d.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(d).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    return d;
  }

  String settlementStatus(long ib, LocalDate d) {
    return jdbc.queryForObject("SELECT status FROM settlement WHERE ib_id = ? AND server_day = ?", String.class, ib, java.sql.Date.valueOf(d));
  }

  // ------------------------------------------------------------------ 主路径

  @AfterEach
  void closeRestoreGate() {
    jdbc.update("DELETE FROM restore_state");
    // #145 残留行检查：本用例提交了没走完的提佣单，客户撤回（走业务入口，审批单一起撤），不留待审单给别的类的任务捡（CI 上留过 3 张）
    if (w == null) return;
    for (java.util.Map<String, Object> r : jdbc.queryForList(
        "SELECT f.request_id, a.id AS approval_id, a.claimed_by FROM fund_tx f JOIN approval a ON a.type = 'CWD' AND a.ref_id = CAST(f.id AS CHAR)"
            + " WHERE f.type = 'COMMISSION_WITHDRAW' AND f.status = 'PENDING' AND f.customer_id = ? AND a.status IN ('PENDING', 'CLAIMED', 'SUSPENDED')", w.cCust)) {
      long approvalId = ((Number) r.get("approval_id")).longValue();
      // 财务领取了的客户撤不了（"财务已在处理"），由领取的财务驳回；没领取的客户撤回
      if (r.get("claimed_by") != null) tx(() -> center.reject(f1, approvalId, "用例收尾"));
      else withdrawals.cancel(w.cCust, (String) r.get("request_id"), "127.0.0.1");
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type = 'COMMISSION_WITHDRAW' AND status = 'PENDING' AND customer_id = ?", Integer.class, w.cCust))
        .as("本用例的提佣单都撤回了").isZero();
  }

  @Test
  @DisplayName("B7-2 #150 🔴1 恢复数据待确认：解除佣金冻结 409 RESTORE_PENDING——日结单仍已冻结、佣金钱包 0 次入账、没有佣金入账资金单、没取单号、限制仍生效、没发 E-20 / E-48；闸门关了照常解冻入账")
  void restorePendingRelease() {
    long id = freeze(w.cCust);
    LocalDate d1 = tradeAndSettle(1);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    BigDecimal[] before = wallet(w.cCust);
    int ledgerBefore = jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet x ON x.id = l.wallet_id WHERE x.customer_id = ? AND x.kind = 'COMMISSION'",
        Integer.class, w.cCust);
    int inBefore = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", Integer.class, w.cCust);
    int docBefore = jdbc.queryForObject("SELECT COALESCE(SUM(last_seq), 0) FROM doc_seq", Integer.class);
    int auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    int mailBefore = jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox", Integer.class);

    assertThat(code(() -> risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true))).isEqualTo("RESTORE_PENDING");
    assertThat(settlementStatus(w.c, d1)).as("日结单仍已冻结").isEqualTo("FROZEN");
    assertThat(wallet(w.cCust)).as("佣金钱包不变").containsExactly(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet x ON x.id = l.wallet_id WHERE x.customer_id = ? AND x.kind = 'COMMISSION'",
        Integer.class, w.cCust)).as("佣金钱包 0 次入账").isEqualTo(ledgerBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", Integer.class, w.cCust)).isEqualTo(inBefore);
    assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(last_seq), 0) FROM doc_seq", Integer.class)).as("没取单号").isEqualTo(docBefore);
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).as("限制不撤").isEqualTo("ACTIVE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).isEqualTo(auditBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox", Integer.class)).as("没发提醒").isEqualTo(mailBefore);

    jdbc.update("DELETE FROM restore_state");
    risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("CREDITED");
    assertThat(wallet(w.cCust)[0]).isGreaterThan(before[0]);
  }

  @Test
  @DisplayName("AC-17-01 W⑰-1 主路径：R1 冻结 C 的佣金 → 提佣单已挂起；冻结期间两天日结 C 的日结单已冻结、佣金钱包不变，B、A 照常入账 → R1 解除 → 两张一次入账、各一条佣金入账资金单，提佣单回待领取（要重新领取），C 收到已恢复")
  void mainPath() {
    CommissionWithdrawalRepo.Row cwd = withdrawals.submit(w.cCust, new BigDecimal("5.00"), "rq-" + next(), "127.0.0.1");
    tx(() -> center.claim(f1, approvalOf(cwd)));
    long id = freeze(w.cCust);
    assertThat(approvalStatus(cwd)).isEqualTo("SUSPENDED");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id = ?", Long.class, approvalOf(cwd))).as("挂起时释放领取人").isNull();
    BigDecimal bBefore = wallet(customerOf(w.b))[0];

    LocalDate d1 = tradeAndSettle(1);
    LocalDate d2 = tradeAndSettle(2);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
    assertThat(settlementStatus(w.c, d2)).isEqualTo("FROZEN");
    assertThat(wallet(w.cCust)).as("佣金钱包不变（冻结的 5.00 是提佣单的）").containsExactly(new BigDecimal("12.00"), new BigDecimal("5.00"), new BigDecimal("0.00"));
    assertThat(settlementStatus(w.b, d1)).isEqualTo("CREDITED");
    assertThat(wallet(customerOf(w.b))[0]).as("B 照常入账").isGreaterThan(bBefore);

    BigDecimal frozenSum = jdbc.queryForObject("SELECT SUM(amount) FROM settlement WHERE ib_id = ? AND status = 'FROZEN'", BigDecimal.class, w.c);
    risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("CREDITED");
    assertThat(settlementStatus(w.c, d2)).isEqualTo("CREDITED");
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo(new BigDecimal("12.00").add(frozenSum));
    assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT s.fund_tx_id) FROM settlement s JOIN fund_tx f ON f.id = s.fund_tx_id WHERE s.ib_id = ? AND s.server_day IN (?, ?)"
        + " AND f.type = 'COMMISSION_IN' AND f.status = 'DONE'", Integer.class, w.c, java.sql.Date.valueOf(d1), java.sql.Date.valueOf(d2))).isEqualTo(2);
    assertThat(approvalStatus(cwd)).as("回待领取，要重新领取").isEqualTo("PENDING");
    assertThat(jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = 'E-20' ORDER BY id", String.class, w.cCust))
        .last().asString().contains("佣金已解冻").contains(frozenSum.toPlainString());
    // E-48 给安全提醒邮箱：入账金额固定两位小数（说明书 32 的 TZ-4；B6-10 审查 🟡5）
    String no = app.crm.customer.api.CustomerNo.display(customerNo(w.cCust));
    assertThat(jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? ORDER BY id DESC LIMIT 1", String.class,
        "%解冻佣金：客户 " + no + "%")).contains("冻结期间的佣金 " + frozenSum.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + " USDT 已入账");
    // 重新领取后能通过
    tx(() -> center.claim(f1, approvalOf(cwd)));
  }

  long customerOf(long ib) {
    return jdbc.queryForObject("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, ib);
  }

  @Test
  @DisplayName("E-48（B6-10，N13）解冻佣金：解除那一刻给每个安全提醒收件人发一封（客户号、操作人、原因）；加冻结、没权限被拒的解除都不发")
  void 解冻佣金发安全提醒() {
    String no = app.crm.customer.api.CustomerNo.display(customerNo(w.cCust));
    String like = "%解冻佣金：客户 " + no + "%";
    long id = freeze(w.cCust);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ?", Integer.class, like)).as("加冻结不发").isZero();
    assertThat(code(() -> risk.release(ctx(r1, "FK-01"), id, "COMMISSION_FREEZE", "x", true))).isEqualTo("FORBIDDEN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ?", Integer.class, like)).as("被拒不发").isZero();
    risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题 E48", true);
    assertThat(jdbc.queryForList("SELECT to_addr FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? ORDER BY to_addr", String.class, like))
        .containsExactly("alert1@example.test", "alert2@example.test");
    String body = jdbc.queryForObject("SELECT body FROM mail_outbox WHERE kind = 'N13_ALERT' AND subject LIKE ? LIMIT 1", String.class, like);
    assertThat(body).contains("核查无问题 E48").contains("员工号 " + r1).contains("Commission unfrozen");
  }

  @Test
  @DisplayName("AC-17-58 / R-11-15：挂起中的提佣单 IB 能撤回，解冻；冻结期间提佣被拒 COMMISSION_FROZEN、不建单")
  void cancelWhileSuspended() {
    CommissionWithdrawalRepo.Row cwd = withdrawals.submit(w.cCust, new BigDecimal("5.00"), "rq-" + next(), "127.0.0.1");
    freeze(w.cCust);
    assertThat(withdrawals.cancellable(cwd)).isTrue();
    withdrawals.cancel(w.cCust, cwd.requestId(), "127.0.0.1");
    assertThat(approvalStatus(cwd)).isEqualTo("WITHDRAWN");
    assertThat(wallet(w.cCust)[1]).isEqualByComparingTo("0.00");
    int n = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", Integer.class, w.cCust);
    assertThat(code(() -> withdrawals.submit(w.cCust, new BigDecimal("1.00"), "rq-" + next(), "127.0.0.1"))).isEqualTo("COMMISSION_FROZEN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", Integer.class, w.cCust)).isEqualTo(n);
  }

  @Test
  @DisplayName("AC-17-54 / R-17-01：冻结佣金要 FY-06（只有 FK-01 → 403、不加）；只对 IB（普通客户 → 409 NOT_IB）；限制出金仍要 FK-01")
  void permsAndIbOnly() {
    assertThat(code(() -> risk.add(ctx(r1, "FK-01"), customerNo(w.cCust), "COMMISSION_FREEZE", "x", true))).isEqualTo("FORBIDDEN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id = ?", Integer.class, w.cCust)).isZero();
    long plain = newCustomer();
    assertThat(code(() -> risk.add(ctx(r1, "FY-06"), customerNo(plain), "COMMISSION_FREEZE", "x", true))).isEqualTo("NOT_IB");
    assertThat(code(() -> risk.add(ctx(r1, "FY-06"), customerNo(w.cCust), "WITHDRAWAL", "x", true))).isEqualTo("FORBIDDEN");

    // 列表：只有 FY-06 的只看到冻结佣金；有 FK-02 的两种都看到
    long frozen = freeze(w.cCust);
    long wd = ((Number) risk.add(ctx(r1, "FK-01"), customerNo(w.cCust), "WITHDRAWAL", "核查资金来源", true).get("id")).longValue();
    assertThat(risk.list(ctx(r1, "FY-06"), 50, null, "ACTIVE").items()).extracting(m -> ((Number) m.get("id")).longValue())
        .contains(frozen).doesNotContain(wd);
    assertThat(risk.list(ctx(r1, "FK-02"), 50, null, "ACTIVE").items()).extracting(m -> ((Number) m.get("id")).longValue())
        .contains(frozen, wd);
    // 只有 FY-06 的不能解除限制出金
    assertThat(code(() -> risk.release(ctx(r1, "FY-06"), wd, "WITHDRAWAL", "x", true))).isEqualTo("FORBIDDEN");
  }

  int denied(String api) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND category = '账号与权限' AND actor_type = 'STAFF' AND actor_id = ?"
        + " AND JSON_UNQUOTE(JSON_EXTRACT(extra_json, '$.api')) = ?", Integer.class, r1, api);
  }

  @Test
  @DisplayName("反例（B171 拆路径后）：服务里按种类卡出的 403 也记一条\"越权访问\"（单独事务），被拒后没有副作用；路径和这条限制的种类不符 → 409、不动")
  void deniedWritesAuditOnly() {
    CommissionWithdrawalRepo.Row cwd = withdrawals.submit(w.cCust, new BigDecimal("5.00"), "rq-" + next(), "127.0.0.1");
    // 1. 只有 FK-01 的加冻结佣金 → 403，不加限制、提佣单不挂起，审计多一条
    int addDenied = denied("POST /api/admin/risk/commission-freezes");
    assertThat(code(() -> risk.add(ctx(r1, "FK-01"), customerNo(w.cCust), "COMMISSION_FREEZE", "x", true))).isEqualTo("FORBIDDEN");
    assertThat(denied("POST /api/admin/risk/commission-freezes")).isEqualTo(addDenied + 1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM restriction WHERE customer_id = ?", Integer.class, w.cCust)).isZero();
    assertThat(approvalStatus(cwd)).isEqualTo("PENDING");

    // 2. 冻结后，只有 FK-01 的从"解除限制出金"路径解这条冻结 → 403，限制仍生效、日结单仍冻结、提佣单仍挂起、钱包不动，审计多一条（带限制编号）
    long id = freeze(w.cCust);
    LocalDate d1 = tradeAndSettle(1);
    BigDecimal[] before = wallet(w.cCust);
    String relApi = "POST /api/admin/risk/restrictions/{id}/release";
    int relDenied = denied(relApi);
    int auditAll = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class);
    assertThat(code(() -> risk.release(ctx(r1, "FK-01"), id, "WITHDRAWAL", "x", true))).isEqualTo("FORBIDDEN");
    assertThat(denied(relApi)).isEqualTo(relDenied + 1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Integer.class)).as("只多这一条").isEqualTo(auditAll + 1);
    assertThat(jdbc.queryForObject("SELECT object_id FROM audit_log WHERE action = '越权访问' ORDER BY id DESC LIMIT 1", String.class))
        .isEqualTo(String.valueOf(id));
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).isEqualTo("ACTIVE");
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
    assertThat(approvalStatus(cwd)).isEqualTo("SUSPENDED");
    assertThat(wallet(w.cCust)).containsExactly(before);

    // 3. 两个权限都有、但走错路径 → 409 RESTRICTION_TYPE_MISMATCH，不动、也不算越权
    assertThat(code(() -> risk.release(ctx(r1, "FK-01", "FY-06"), id, "WITHDRAWAL", "x", true))).isEqualTo("RESTRICTION_TYPE_MISMATCH");
    assertThat(denied(relApi)).isEqualTo(relDenied + 1);
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).isEqualTo("ACTIVE");
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
  }

  // ------------------------------------------------------------------ 佣金钱包调账（R-11-18、38 的 F17、S-Q39）

  @Autowired
  app.crm.funds.adjustment.AdjustmentService adjustments;

  @Test
  @DisplayName("AC-11-62 / AC-38-18 佣金钱包调账：可提 7.00（在审提佣冻结 5.00 不动）→ 普通减 7.01 被拒、7.00 通过；扣回 3.00 → 扣到可提 0、记佣金钱包欠款 3.00；提佣被驳回解冻的 5.00 先还欠款；主钱包不动")
  void commissionWalletAdjustment() {
    CommissionWithdrawalRepo.Row cwd = withdrawals.submit(w.cCust, new BigDecimal("5.00"), "rq-" + next(), "127.0.0.1");
    Reviewer z1 = reviewer("Z1", "ZJ-08");
    Reviewer z2 = reviewer("Z2", "ZJ-08");
    AdminContext c1 = new AdminContext(z1.staffId(), "Z1", "z1@example.test", "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
    String no = customerNo(w.cCust);
    BigDecimal mainBefore = mainBalance();
    assertThat(code(() -> adjustments.create(c1, no, "COMMISSION", "SUBTRACT", new BigDecimal("7.01"), "NORMAL", null, "修正"))).isEqualTo("AVAILABLE_INSUFFICIENT");
    long a = adjustments.create(c1, no, "COMMISSION", "SUBTRACT", new BigDecimal("7.00"), "NORMAL", null, "修正");
    approveAdjustment(z2, a);
    assertThat(wallet(w.cCust)).containsExactly(new BigDecimal("5.00"), new BigDecimal("5.00"), new BigDecimal("0.00"));

    // 第 6 批 B6-3 起只有领取人能从差异发起扣回：差异建成 Z1 已领取。
    // 差异类型用 TopUP 金额不符：B6-5（#119 审查，B304 第 3 次）起 TopUP 冲正的差异只能等额扣主钱包，不能再拿来演示佣金钱包扣回
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, party_amount, status, claimed_by, claimed_at_utc,"
        + " found_at_utc, last_seen_at_utc, seen_count)"
        + " VALUES (CURDATE(), 'TOPUP', 'TOPUP_AMOUNT_MISMATCH', ?, ?, 3.00, 3.00, 'PROCESSING', ?, NOW(3), NOW(3), NOW(3), 1)", "b58-" + UUID.randomUUID(), w.cCust,
        z1.staffId());
    long diff = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    long b = adjustments.create(c1, no, "COMMISSION", "SUBTRACT", new BigDecimal("3.00"), "CLAWBACK", diff, "多发佣金扣回");
    approveAdjustment(z2, b);
    assertThat(wallet(w.cCust)).as("扣到可提 0，剩下记欠款，冻结不动").containsExactly(new BigDecimal("5.00"), new BigDecimal("5.00"), new BigDecimal("3.00"));
    assertThat(health.checkCustomer(w.cCust).mismatches()).as("B6-7：在审提佣冻着 5.00、欠款 3.00 时钱包核对也对得上").isEmpty();

    tx(() -> center.claim(f1, approvalOf(cwd)));
    tx(() -> center.reject(f1, approvalOf(cwd), "核对中"));
    assertThat(wallet(w.cCust)).as("解冻回来的先还欠款（S-Q39）").containsExactly(new BigDecimal("2.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(mainBalance()).isEqualByComparingTo(mainBefore);
    assertThat(jdbc.queryForList("SELECT wallet_kind FROM fund_tx WHERE id IN (?, ?)", String.class, a, b)).containsOnly("COMMISSION");

    // B6-7 钱包核对（技术方案 7.5 用例"用 AC-11-62 的数据跑 → 0 条；直接改库把余额加 1 → 1 条"）：调账、扣回记欠款、驳回解冻先还欠款走完，三项都对得上
    assertThat(health.checkCustomer(w.cCust).mismatches()).as("真实流程走完，余额 = 流水合计、欠款 = 最后一条流水、冻结 = 在途单子").isEmpty();
    jdbc.update("UPDATE wallet SET balance = balance + 1 WHERE customer_id = ? AND kind = 'COMMISSION'", w.cCust);
    try {
      var bad = health.checkCustomer(w.cCust);
      assertThat(bad.mismatchCount()).isEqualTo(1);
      assertThat(bad.mismatches().get(0)).extracting("kind", "item").containsExactly("COMMISSION", "BALANCE");
      assertThat(bad.mismatches().get(0).wallet()).isEqualByComparingTo("3.00");
      assertThat(bad.mismatches().get(0).expected()).isEqualByComparingTo("2.00");
    } finally {
      jdbc.update("UPDATE wallet SET balance = balance - 1 WHERE customer_id = ? AND kind = 'COMMISSION'", w.cCust);
    }
  }

  @Autowired
  app.crm.funds.api.FundsHealth health;

  Reviewer reviewer(String name, String perm) {
    long id = staff(name);
    return new Reviewer(id, name, name + "@example.test", false, Set.of(Reviewer.VIEW_PERM, perm), null, "127.0.0.1");
  }

  void approveAdjustment(Reviewer by, long fundTx) {
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(fundTx));
    tx(() -> center.claim(by, aid));
    tx(() -> center.approve(by, aid));
  }

  BigDecimal mainBalance() {
    List<BigDecimal> r = jdbc.queryForList("SELECT balance FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", BigDecimal.class, w.cCust);
    return r.isEmpty() ? BigDecimal.ZERO : r.get(0);
  }

  // ------------------------------------------------------------------ 只能一个（闸门：另一条连接锁住 C 的客户行，从 data_lock_waits 看到两边都在等再放开）

  @Autowired
  org.springframework.core.env.Environment env;

  @Test
  @DisplayName("只能一个：解除冻结和 00:20 日结同时 → C 的每张日结单只入账一次（解冻前已冻结的、这次新结的都是一张资金单），佣金钱包对得上")
  void releaseVsSettle() throws Exception {
    long id = freeze(w.cCust);
    LocalDate d1 = tradeAndSettle(1);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
    // 第二天的成交算好，等 00:20 日结
    clock.set(now.plus(Duration.ofDays(2)));
    fixture.cursorAt(clock.instant().minus(Duration.ofMinutes(30)));
    out(w.budi, clock.instant().minusSeconds(100), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    LocalDate d2 = ServerTime.serverDay(clock.instant());
    clock.set(ServerTime.toUtc(d2.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    BigDecimal before = wallet(w.cCust)[0];
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      List<java.util.concurrent.Future<String>> fs;
      try (CustomerGate g = new CustomerGate(w.cCust)) {
        fs = List.of(pool.submit(() -> code(() -> risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true))), pool.submit(() -> settle.settle(d2).outcome().name()));
        g.await(2, fs);
      }
      assertThat(fs.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("OK");
      assertThat(fs.get(1).get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo("DONE");
    } finally {
      pool.shutdownNow();
    }
    assertThat(settlementStatus(w.c, d1)).isEqualTo("CREDITED");
    assertThat(settlementStatus(w.c, d2)).isEqualTo("CREDITED");
    BigDecimal sum = jdbc.queryForObject("SELECT SUM(amount) FROM settlement WHERE ib_id = ? AND server_day IN (?, ?)", BigDecimal.class, w.c, java.sql.Date.valueOf(d1),
        java.sql.Date.valueOf(d2));
    assertThat(wallet(w.cCust)[0]).isEqualByComparingTo(before.add(sum));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx f JOIN settlement s ON s.fund_tx_id = f.id WHERE s.ib_id = ? AND s.server_day IN (?, ?)", Integer.class, w.c,
        java.sql.Date.valueOf(d1), java.sql.Date.valueOf(d2))).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN' AND amount > 0", Integer.class, w.cCust))
        .as("佣金入账资金单：第一次日结 1 张 + d1、d2 各 1 张").isEqualTo(3);
  }

  @Test
  @DisplayName("只能一个（契约 G 用真入口）：通过提佣和冻结佣金同时 → 结果和先后顺序一致：先通过 = 已到账、冻结时没有可挂的；先冻结 = 提佣单挂起、通过被拒、钱没动")
  void approveVsFreeze() throws Exception {
    CommissionWithdrawalRepo.Row cwd = withdrawals.submit(w.cCust, new BigDecimal("5.00"), "rq-" + next(), "127.0.0.1");
    tx(() -> center.claim(f1, approvalOf(cwd)));
    review.review(cwd.id(), day.plusDays(1));
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    List<String> got;
    try {
      List<java.util.concurrent.Future<String>> fs;
      try (CustomerGate g = new CustomerGate(w.cCust)) {
        fs = List.of(pool.submit(() -> code(() -> tx(() -> center.approve(f1, approvalOf(cwd), null)))), pool.submit(() -> code(() -> freeze(w.cCust))));
        g.await(2, fs);
      }
      got = List.of(fs.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS), fs.get(1).get(30, java.util.concurrent.TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
    assertThat(got.get(1)).as("冻结总能加上").isEqualTo("OK");
    if ("OK".equals(got.get(0))) {
      assertThat(approvalStatus(cwd)).isEqualTo("APPROVED");
      assertThat(wallet(w.cCust)).containsExactly(new BigDecimal("7.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    } else {
      assertThat(approvalStatus(cwd)).isEqualTo("SUSPENDED");
      assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, cwd.id())).isEqualTo("PENDING");
      assertThat(wallet(w.cCust)).containsExactly(new BigDecimal("12.00"), new BigDecimal("5.00"), new BigDecimal("0.00"));
    }
  }

  @Autowired
  app.crm.rebate.internal.CommissionWithdrawalReview review;

  /** 闸门：迁移账号的连接锁住这位客户的客户行，等应用里的请求排到锁上再放开 */
  final class CustomerGate implements AutoCloseable {
    final java.sql.Connection conn;

    CustomerGate(long customer) throws java.sql.SQLException {
      conn = connect();
      conn.setAutoCommit(false);
      try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, customer);
        ps.executeQuery().close();
      }
    }

    java.sql.Connection connect() throws java.sql.SQLException {
      return java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
    }

    long waiting() throws java.sql.SQLException {
      try (java.sql.Connection c = connect(); java.sql.Statement st = c.createStatement();
          java.sql.ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
        rs.next();
        return rs.getLong(1);
      }
    }

    void await(int n, List<? extends java.util.concurrent.Future<?>> tasks) throws Exception {
      long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
      while (waiting() < n) {
        for (java.util.concurrent.Future<?> f : tasks) if (f.isDone()) throw new AssertionError("有请求没在锁上排队就做完了：" + f.get());
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没有 " + n + " 个请求在等锁（现在 " + waiting() + " 个）");
        Thread.sleep(20);
      }
    }

    @Override
    public void close() throws java.sql.SQLException {
      try {
        conn.rollback();
      } finally {
        conn.close();
      }
    }
  }

  // ------------------------------------------------------------------ crm-gap-insert-legacy#1 存量 #10（解冻佣金：锁提佣单的间隙 → 插佣金入账资金单，外层重试一次）

  /** 前 n 次调"建资金单"抛 MySQL 错误码 code（1213 死锁 / 1205 等锁超时，Spring 翻成的同一类异常），之后原样调真的；返回调用次数 */
  private java.util.concurrent.atomic.AtomicInteger failFirst(int n, int code) {
    java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
    org.mockito.Mockito.doAnswer(inv -> {
      if (calls.incrementAndGet() <= n) {
        throw new org.springframework.dao.CannotAcquireLockException("模拟 " + code,
            new java.sql.SQLException(code == 1213 ? "Deadlock found when trying to get lock" : "Lock wait timeout exceeded", "40001", code));
      }
      return inv.callRealMethod();
    }).when(fundTx).createInTx(org.mockito.ArgumentMatchers.any());
    return calls;
  }

  long commissionIn(long customer) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", Long.class, customer);
  }

  @Test
  @DisplayName("存量 #10（crm-gap-insert-legacy#1，主会话定 A）：解冻佣金建\"佣金入账\"资金单时死锁（1213）→ 整个事务回滚、重做一次 → 照常入账、限制已解除；"
      + "连着两次死锁照常报错、什么都没改；等锁超时（1205）不重试（改前没有重试：第一次死锁就报错，本用例红）")
  void gapLegacy10ReleaseRetriesOnceOnDeadlock() {
    long id = freeze(w.cCust);
    LocalDate d1 = tradeAndSettle(1);
    assertThat(settlementStatus(w.c, d1)).isEqualTo("FROZEN");
    long inBefore = commissionIn(w.cCust);
    try {
      // 等锁超时：不重试，照常报错，什么都没改
      java.util.concurrent.atomic.AtomicInteger calls = failFirst(1, 1205);
      assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true)))
          .isInstanceOf(org.springframework.dao.PessimisticLockingFailureException.class);
      assertThat(calls.get()).as("1205 不重试").isEqualTo(1);
      // 连着两次死锁：只重试一次，第二次照常报错
      calls = failFirst(2, 1213);
      Throwable twice = org.assertj.core.api.Assertions.catchThrowable(() -> risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true));
      assertThat(twice).isInstanceOf(org.springframework.dao.PessimisticLockingFailureException.class);
      assertThat(calls.get()).as("死锁最多重做 1 次").isEqualTo(2);
      assertThat(settlementStatus(w.c, d1)).as("回滚：日结单仍已冻结").isEqualTo("FROZEN");
      assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).as("回滚：限制仍生效").isEqualTo("ACTIVE");
      assertThat(commissionIn(w.cCust)).as("回滚：没有佣金入账资金单").isEqualTo(inBefore);
      // 死锁一次：重做一次成功
      calls = failFirst(1, 1213);
      risk.release(ctx(r1, "FY-06"), id, "COMMISSION_FREEZE", "核查无问题", true);
      assertThat(calls.get()).isEqualTo(2);
    } finally {
      org.mockito.Mockito.reset(fundTx);
    }
    assertThat(settlementStatus(w.c, d1)).isEqualTo("CREDITED");
    assertThat(jdbc.queryForObject("SELECT status FROM restriction WHERE id = ?", String.class, id)).isEqualTo("RELEASED");
    assertThat(commissionIn(w.cCust)).as("只入账一次：一张日结单一条佣金入账资金单").isEqualTo(inBefore + 1);
  }
}
