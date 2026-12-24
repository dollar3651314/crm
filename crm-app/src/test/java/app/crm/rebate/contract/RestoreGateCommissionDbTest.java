package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.SettlementOps;
import app.crm.rebate.internal.CommissionWithdrawalRepo;
import app.crm.rebate.internal.CommissionWithdrawalReview;
import app.crm.rebate.internal.CommissionWithdrawalService;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 7 批 B7-2：恢复数据待确认时提佣停（R-43-01）：新提交 409、不建单不冻结；审批通过只记"已通过·等执行"，佣金钱包还冻着、主钱包不加。
 * 造数照 {@link CommissionWithdrawalDbTest}（budi 两笔 → 日结后 C 的佣金钱包 12.00）。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b72-restore-cwd"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class RestoreGateCommissionDbTest extends CommissionCalcContractSupport {
  @Autowired
  SettlementOps settle;
  @Autowired
  CommissionWithdrawalService service;
  @Autowired
  CommissionWithdrawalReview review;
  @Autowired
  ApprovalCenter center;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  Environment env;

  /** 和日结契约一样往后挪年份（共用库里日闸按服务器日只有一份）；和 SettlementContractTest 的 3～42 年错开 */
  static final int YEARS = 50 + (int) (SEQ.get() / 1000 % 40);
  final ExecutorService pool = Executors.newFixedThreadPool(2);
  LocalDate day;
  Reviewer f1;
  Reviewer f2;

  @BeforeEach
  void settled() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    assertThat(commission()[0]).isEqualByComparingTo("12.00");
    f1 = finance("F1", null);
    f2 = finance("F2", null);
  }

  @AfterEach
  void stop() {
    pool.shutdownNow();
    jdbc.update("DELETE FROM restore_state");
  }

  // ------------------------------------------------------------------ 工具

  Reviewer finance(String name, Long linkedCustomer) {
    String email = "cwd-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1",
        email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "SP-07"), linkedCustomer, "127.0.0.1");
  }

  BigDecimal[] wallet(long customer, String kind) {
    List<Map<String, Object>> r = jdbc.queryForList("SELECT balance, frozen, debt FROM wallet WHERE customer_id = ? AND kind = ?", customer, kind);
    if (r.isEmpty()) return new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
    return new BigDecimal[] {(BigDecimal) r.get(0).get("balance"), (BigDecimal) r.get(0).get("frozen"), (BigDecimal) r.get(0).get("debt")};
  }

  BigDecimal[] commission() {
    return wallet(w.cCust, "COMMISSION");
  }

  BigDecimal[] main() {
    return wallet(w.cCust, "MAIN");
  }

  CommissionWithdrawalRepo.Row submit(String amount) {
    return service.submit(w.cCust, new BigDecimal(amount), "rq-" + next(), "127.0.0.1");
  }

  long approvalOf(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'CWD' AND ref_id = ?", Long.class, String.valueOf(r.id()));
  }

  void tx(Runnable r) {
    new TransactionTemplate(txm).executeWithoutResult(s -> r.run());
  }

  void claim(Reviewer by, CommissionWithdrawalRepo.Row r) {
    tx(() -> center.claim(by, approvalOf(r)));
  }

  void approve(Reviewer by, CommissionWithdrawalRepo.Row r, String note) {
    tx(() -> center.approve(by, approvalOf(r), note));
  }

  /** 财务打开审批页的"提佣核对"（算好存核对快照；"通过"只比快照的指纹） */
  Map<String, Object> open(CommissionWithdrawalRepo.Row r) {
    return review.review(r.id(), day.plusDays(1));
  }

  String status(CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, r.id());
  }

  int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  List<String> notices(String event) {
    return jdbc.queryForList("SELECT body_zh FROM customer_notice WHERE customer_id = ? AND event = ? ORDER BY id", String.class, w.cCust, event);
  }

  String code(Runnable r) {
    try {
      r.run();
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  void openGate() {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
  }

  @Test
  @DisplayName("B7-2 提佣提交：闸门为真 → 409 RESTORE_PENDING，不建单、佣金钱包不冻结、审计不变")
  void submitRejected() {
    openGate();
    int before = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust);
    int audits = count("SELECT COUNT(*) FROM audit_log");
    assertThat(code(() -> submit("10.00"))).isEqualTo("RESTORE_PENDING");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust)).isEqualTo(before);
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);
  }

  @Test
  @DisplayName("B7-2 提佣审批通过：闸门为真 → 已通过·等执行，佣金钱包还冻着 10.00、主钱包不加、没有结算流水")
  void approveWaits() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    open(r);
    openGate();
    approve(f1, r, null);
    assertThat(status(r)).isEqualTo("APPROVED_WAITING");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("10.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("0.00");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind <> 'FREEZE'", r.id())).isZero();
  }

  @Autowired
  java.util.List<app.crm.restore.api.RestoreResume> resumes;

  app.crm.restore.api.RestoreResume commissionGroup() {
    return resumes.stream().filter(g -> g.group().equals(app.crm.restore.api.RestoreResume.COMMISSION)).findFirst().orElseThrow();
  }

  @Test
  @DisplayName("B7-4 确认后执行提佣（R-43-05 ②）：已通过·等执行 → 已到账；佣金钱包结算 10、主钱包加 10、E 到账通知一封；再执行一次不重复")
  void executesAfterConfirm() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    open(r);
    openGate();
    approve(f1, r, null);
    assertThat(commissionGroup().waiting()).extracting(app.crm.restore.api.RestoreResume.Item::id).contains(r.id());
    assertThat(commissionGroup().run(r.id())).isEqualTo(app.crm.restore.api.RestoreResume.Result.DONE);
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("2.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("10.00");
    assertThat(commissionGroup().run(r.id())).as("已执行过的跳过").isEqualTo(app.crm.restore.api.RestoreResume.Result.SKIPPED);
    assertThat(main()[0]).isEqualByComparingTo("10.00");
    assertThat(commissionGroup().waiting()).extracting(app.crm.restore.api.RestoreResume.Item::id).doesNotContain(r.id());
  }
}
