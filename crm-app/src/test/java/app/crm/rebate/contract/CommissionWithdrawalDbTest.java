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
 * B5-4 提佣（主流程第 7～9 步；任务书 -4 B5-4，说明书 R-11-08～R-11-15，技术方案 6.10、6.11）。造数沿用契约 E / F 那一套：
 * budi（上级 C）两笔 1.00 手 → 00:20 日结后 C 的佣金钱包 12.00（AC-11-01 的前置）。
 * 并发用例用闸门（另一条连接锁住 C 的两只钱包），从 {@code performance_schema.data_lock_waits} 看到对方真的在等锁再放开，不靠睡。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b54-cwd"})
@ActiveProfiles("test")
@Import(CommissionCalcContractSupport.Config.class)
class CommissionWithdrawalDbTest extends CommissionCalcContractSupport {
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
  /** 闸门用例（规则 15）在锁审批单后读标记；别的用例照常走真方法 */
  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  app.crm.approval.internal.ApprovalRepo approvalRepo;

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

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("AC-11-03 主流程（演示路径第 7～9 步）：C 提 10.00 → 冻结、可提 2.00、建审批单、E-29 已提交 → F1 领取、核对一致 → 通过：佣金钱包 2.00 / 冻结 0、主钱包 +10.00、两条流水、E-29 已到你的钱包")
  void mainPath() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    assertThat(r.status()).isEqualTo("PENDING");
    assertThat(r.txNo()).startsWith("CWD-");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("10.00"), new BigDecimal("0.00"));
    assertThat(jdbc.queryForMap("SELECT type, status, wallet_kind FROM fund_tx WHERE id = ?", r.id()))
        .containsEntry("type", "COMMISSION_WITHDRAW").containsEntry("wallet_kind", "COMMISSION");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r))).isEqualTo("PENDING");
    assertThat(notices("E-29")).hasSize(1).first().asString().contains("10.00");

    claim(f1, r);
    // 审批页：本次金额、余额和冻结、按日汇总、重算一致、没有红条
    Map<String, Object> page = review.review(r.id(), day.plusDays(1));
    assertThat(page).containsEntry("amount", "10.00").containsEntry("balance", "12.00").containsEntry("frozen", "10.00").containsEntry("itemCount", 2);
    assertThat((List<?>) page.get("byDay")).hasSize(1);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "SAME").containsEntry("booked", "12.00").containsEntry("recomputed", "12.00");
    assertThat((List<?>) page.get("red")).isEmpty();

    approve(f1, r, null);
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("2.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForList("SELECT CONCAT(w.kind, ':', l.kind, ':', l.delta) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE l.fund_tx_id = ?"
        + " AND l.kind <> 'FREEZE' ORDER BY l.id", String.class, r.id())).containsExactly("COMMISSION:SETTLE:-10.00", "MAIN:CREDIT:10.00");
    assertThat(notices("E-29")).hasSize(2).last().asString().contains("已到你的钱包").doesNotContain("欠款");
  }

  @Test
  @DisplayName("E-47（B6-10，N13）提佣通过的金额算进审批人当天累计（approval_day_total +10.00）；驳回的不算")
  void 提佣通过算进审批人当天累计() {
    java.util.function.Supplier<BigDecimal> total = () -> jdbc.queryForObject(
        "SELECT COALESCE(SUM(total), 0) FROM approval_day_total WHERE reviewer_id = ?", BigDecimal.class, f1.staffId());
    BigDecimal before = total.get();
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    review.review(r.id(), day.plusDays(1)); // 先打开提佣核对（R-11-06），才能通过
    approve(f1, r, null);
    assertThat(total.get().subtract(before)).isEqualByComparingTo("10.00");
    CommissionWithdrawalRepo.Row r2 = submit("1.00");
    claim(f1, r2);
    tx(() -> center.reject(f1, approvalOf(r2), "不提"));
    assertThat(total.get().subtract(before)).as("驳回不算").isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("AC-11-02 驳回：原因必填，解冻、可提回到 12.00，C 收到带原因的站内信 + 邮件")
  void reject() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    tx(() -> center.reject(f1, approvalOf(r), "核对中"));
    assertThat(status(r)).isEqualTo("REJECTED");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(notices("E-29")).last().asString().contains("核对中").contains("已驳回").doesNotContain("未通过");
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, w.cCust);
    assertThat(count("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND body LIKE '%核对中%'", email)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-11-10、11：可提 12.00 时提 12.01 被拦、12.00 能提；已有 10.00 在审（可提 2.00）再提 2.01 被拦、2.00 能提，冻结 12.00，两张都要审")
  void overAvailable() {
    assertThat(code(() -> submit("12.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
    CommissionWithdrawalRepo.Row a = submit("10.00");
    assertThat(code(() -> submit("2.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
    CommissionWithdrawalRepo.Row b = submit("2.00");
    assertThat(commission()).containsExactly(new BigDecimal("12.00"), new BigDecimal("12.00"), new BigDecimal("0.00"));
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'CWD' AND ref_id IN (?, ?) AND status = 'PENDING'", String.valueOf(a.id()), String.valueOf(b.id())))
        .isEqualTo(2);
    assertThat(code(() -> submit("0.01"))).isEqualTo("COMMISSION_OVER_AVAILABLE");
  }

  @Test
  @DisplayName("AC-11-52 主钱包欠款 3.00：通过 → 主钱包先还欠款，余额 7.00、欠款 0，多一条还欠款流水；站内信写\"已归还欠款 3.00\"")
  void mainWalletDebt() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    jdbc.update("UPDATE wallet SET debt = 3.00 WHERE customer_id = ? AND kind = 'MAIN' AND balance = 0 AND frozen = 0", w.cCust);
    claim(f1, r);
    open(r);
    approve(f1, r, null);
    assertThat(main()).containsExactly(new BigDecimal("7.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(commission()[0]).isEqualByComparingTo("2.00");
    assertThat(jdbc.queryForList("SELECT CONCAT(w.kind, ':', l.kind) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE l.fund_tx_id = ? AND l.kind <> 'FREEZE'"
        + " ORDER BY l.id", String.class, r.id())).containsExactly("COMMISSION:SETTLE", "MAIN:REPAY", "MAIN:CREDIT");
    assertThat(notices("E-29")).last().asString().contains("已归还欠款 3.00");
  }

  @Test
  @DisplayName("AC-11-53 撤回：没人领取时能撤，解冻；领取后撤回被拒\"财务已在处理\"，门户撤回按钮灰")
  void cancel() {
    CommissionWithdrawalRepo.Row a = submit("10.00");
    assertThat(service.cancellable(a)).isTrue();
    service.cancel(w.cCust, a.requestId(), "127.0.0.1");
    assertThat(status(a)).isEqualTo("WITHDRAWN");
    assertThat(commission()[1]).isEqualByComparingTo("0.00");
    CommissionWithdrawalRepo.Row b = submit("10.00");
    claim(f1, b);
    assertThat(service.cancellable(b)).isFalse();
    assertThatThrownBy(() -> service.cancel(w.cCust, b.requestId(), "127.0.0.1")).isInstanceOf(BizException.class).hasMessageContaining("财务已在处理");
    assertThat(status(b)).isEqualTo("PENDING");
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("AC-11-54 财务 F1 本人也是这位 IB：不能领取自己的提佣单；F2 能领")
  void cannotReviewSelf() {
    CommissionWithdrawalRepo.Row r = submit("5.00");
    Reviewer self = finance("F1-IB", w.cCust);
    assertThat(code(() -> claim(self, r))).isEqualTo("SELF_CUSTOMER");
    claim(f2, r);
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM approval WHERE id = ?", Long.class, approvalOf(r))).isEqualTo(f2.staffId());
  }

  @Test
  @DisplayName("AC-11-12（重算部分）：一条明细记账 6.50、重算 6.00 → 页面\"差 0.50\"红条；不写说明点通过 409 APPROVE_NOTE_REQUIRED、什么都不改，写了说明才过")
  void redBarNeedsNote() {
    long item = jdbc.queryForObject("SELECT MIN(id) FROM commission_item WHERE ib_id = ? AND server_day = ?", Long.class, w.c, java.sql.Date.valueOf(day));
    jdbc.update("UPDATE commission_item SET amount = 6.50 WHERE id = ?", item);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    Map<String, Object> page = review.review(r.id(), day.plusDays(1));
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "DIFF").containsEntry("diff", "0.50");
    assertThat((List<String>) page.get("red")).containsExactly("RECOMPUTE");
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    assertThat(status(r)).isEqualTo("PENDING");
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
    approve(f1, r, "已和运营核对，差额另行调账");
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT result_reason FROM approval WHERE id = ?", String.class, approvalOf(r))).contains("另行调账");
  }

  @Test
  @DisplayName("#96 审查 🔴：没打开核对就点通过 → 409 REVIEW_REQUIRED；打开核对之后又入账一张日结单 → 409 REVIEW_STALE、什么都不改；刷新核对后能通过")
  void staleReview() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("REVIEW_REQUIRED");
    assertThat((List<?>) open(r).get("red")).isEmpty();
    // 核对之后：budi 又成交一笔，第二天日结入账（新明细进了核对范围）
    clock.set(now.plus(Duration.ofDays(2)));
    fixture.cursorAt(clock.instant().minus(Duration.ofMinutes(30)));
    out(w.budi, clock.instant().minusSeconds(100), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    LocalDate d2 = ServerTime.serverDay(clock.instant());
    clock.set(ServerTime.toUtc(d2.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(d2).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    claim(f1, r); // 时钟往后挪了两天，原来的领取已过 30 分钟，重新领
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("REVIEW_STALE");
    assertThat(status(r)).isEqualTo("PENDING");
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
    assertThat(main()[0]).isEqualByComparingTo("0.00");
    assertThat((Integer) review.review(r.id(), d2.plusDays(1)).get("itemCount")).isEqualTo(3);
    approve(f1, r, null);
    assertThat(status(r)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("#96 审查 🟡2：打开核对时没冻结、之后风控冻结了佣金 → 通过时锁下重查到冻结，没写说明 409 APPROVE_NOTE_REQUIRED；冻结后提交 409 COMMISSION_FROZEN、不建单")
  void frozenAfterReview() {
    CommissionWithdrawalRepo.Row r = submit("5.00");
    claim(f1, r);
    assertThat((List<?>) open(r).get("red")).isEmpty();
    freeze(w.cCust);
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    assertThat(status(r)).isEqualTo("PENDING");
    int before = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust);
    assertThat(code(() -> submit("1.00"))).isEqualTo("COMMISSION_FROZEN");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust)).isEqualTo(before);
    assertThat(commission()[1]).isEqualByComparingTo("5.00");
    approve(f1, r, "风控已确认这笔可以放");
    assertThat(status(r)).isEqualTo("DONE");
  }

  void freeze(long customer) {
    LocalDateTime t = LocalDateTime.now();
    jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)"
        + " VALUES (?, 'COMMISSION_FREEZE', 'ACTIVE', '测试', 'SYSTEM', '系统', ?, ?, ?)", customer, t, t, t);
  }

  /** 把这位 IB 核对范围里的一条明细复制 n 份（新成交号；withDeals 时连成交副本一起复制，重算会真的走一遍），挂在同一张已入账日结单上 */
  void copyItems(int n, boolean withDeals) {
    Map<String, Object> src = jdbc.queryForMap("SELECT MIN(id) AS id, MIN(deal) AS deal FROM commission_item WHERE ib_id = ? AND server_day = ?", w.c,
        java.sql.Date.valueOf(day));
    long srcDeal = jdbc.queryForObject("SELECT deal FROM commission_item WHERE id = ?", Long.class, src.get("id"));
    long base = SEQ.getAndAdd(n + 10L) + 1;
    String nums = "(SELECT a.d + b.d * 10 + c.d * 100 + e.d * 1000 + f.d * 10000 AS k FROM " + digits("a") + ", " + digits("b") + ", " + digits("c") + ", "
        + digits("e") + ", " + digits("f") + ") x WHERE x.k < ?";
    if (withDeals) {
      String cols = cols("deal_copy");
      jdbc.update("INSERT INTO deal_copy (deal, " + cols + ") SELECT ? + x.k, " + prefixed(cols, "s") + " FROM deal_copy s, " + nums + " AND s.deal = ?", base, n, srcDeal);
    }
    String cols = cols("commission_item");
    jdbc.update("INSERT INTO commission_item (deal, " + cols + ") SELECT ? + x.k, " + prefixed(cols, "s") + " FROM commission_item s, " + nums + " AND s.id = ?",
        base, n, src.get("id"));
  }

  static String digits(String alias) {
    return "(SELECT 0 AS d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7"
        + " UNION ALL SELECT 8 UNION ALL SELECT 9) " + alias;
  }

  /** 这张表除 id、deal、生成列以外的列 */
  String cols(String table) {
    return String.join(", ", jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = ?"
        + " AND column_name NOT IN ('id', 'deal') AND extra NOT LIKE '%GENERATED%' ORDER BY ordinal_position", String.class, table));
  }

  static String prefixed(String cols, String alias) {
    return String.join(", ", java.util.Arrays.stream(cols.split(", ")).map(c -> alias + "." + c).toList());
  }

  @Test
  @DisplayName("#96 审查 🔴 量级：核对范围约 2 万条明细（IB 第一次提佣、范围是全部历史）→ 核对在事务外算完存快照；\"通过\"在事务限时 30 秒内、实际 < 3 秒完成（钱包锁只在这个事务里持有）")
  void approveWithManyItems() {
    copyItems(20_000, true);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    long t0 = System.nanoTime();
    Map<String, Object> page = open(r);
    long reviewMs = (System.nanoTime() - t0) / 1_000_000;
    assertThat(page).containsEntry("itemCount", 20_002);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "SAME");
    TransactionTemplate approveTx = new TransactionTemplate(txm);
    approveTx.setTimeout(app.crm.admin.auth.ApprovalAdminService.APPROVE_TX_TIMEOUT_SECONDS);
    long t1 = System.nanoTime();
    approveTx.executeWithoutResult(st -> center.approve(f1, approvalOf(r), null));
    long approveMs = (System.nanoTime() - t1) / 1_000_000;
    System.out.println("[B5-4 量级] 明细 20002 条：打开核对 " + reviewMs + " ms，通过事务（含钱包锁持有）" + approveMs + " ms");
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(approveMs).as("通过的事务（锁钱包到提交）要很短，不随明细条数变长").isLessThan(3_000);
  }

  /** B214/B222：打开核对（2 万条明细全部重算）的上限。改前逐笔重算本机约 40 秒、CI 更慢；60 秒是 nginx 请求超时，留够余量 */
  static final long REVIEW_LIMIT_MS = 10_000;

  @Test
  @DisplayName("B214/B222 主流程：约 2 万条明细的提佣单，财务打开核对 < 10 秒（不撞 60 秒请求超时），每一条真的重算：3 条记账多 0.50 → 差 1.50、红条 RECOMPUTE、"
      + "不一致清单正好是这 3 笔；金额合计和逐条算的一致（记账 120,013.50 / 重算 120,012.00）；写说明后通过，钱包扣 10.00")
  void reviewManyItemsInTime() {
    copyItems(20_000, true);
    List<Long> bumped = jdbc.queryForList("SELECT deal FROM commission_item WHERE ib_id = ? AND server_day = ? ORDER BY deal DESC LIMIT 3", Long.class, w.c,
        java.sql.Date.valueOf(day));
    for (long deal : bumped) jdbc.update("UPDATE commission_item SET amount = amount + 0.50 WHERE deal = ? AND ib_id = ?", deal, w.c);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    long t0 = System.nanoTime();
    Map<String, Object> page = open(r);
    long reviewMs = (System.nanoTime() - t0) / 1_000_000;
    System.out.println("[B214 量级] 明细 20002 条：打开核对（含全部重算）" + reviewMs + " ms");
    assertThat(page).containsEntry("itemCount", 20_002);
    Map<String, Object> rc = (Map<String, Object>) page.get("recompute");
    // 每条 6.00（budi 1.00 手 × C 的额度）：20,002 条 × 6.00 = 120,012.00；记账多了 3 × 0.50
    assertThat(rc).containsEntry("status", "DIFF").containsEntry("booked", "120013.50").containsEntry("recomputed", "120012.00").containsEntry("diff", "1.50")
        .containsEntry("incomplete", 0);
    assertThat(((List<Map<String, Object>>) rc.get("mismatches")).stream().map(m -> ((Number) m.get("deal")).longValue()).toList())
        .containsExactlyInAnyOrderElementsOf(bumped);
    assertThat((List<String>) page.get("red")).containsExactly("RECOMPUTE");
    assertThat(reviewMs).as("打开核对（2 万条全部重算）要在请求超时之前很早完成").isLessThan(REVIEW_LIMIT_MS);
    // 核对快照照旧：通过只比指纹，事务限时 30 秒内
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    TransactionTemplate approveTx = new TransactionTemplate(txm);
    approveTx.setTimeout(app.crm.admin.auth.ApprovalAdminService.APPROVE_TX_TIMEOUT_SECONDS);
    approveTx.executeWithoutResult(st -> center.approve(f1, approvalOf(r), "3 笔记账多 0.50，另行调账"));
    assertThat(status(r)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("2.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
  }

  @Test
  @DisplayName("B214 复审 🟡2 真实分布：顶级 IB A 的约 2 万条明细来自 3,000 个账号、3 个链底（C、B、D 三条链）、两种格子、37 种手数 → 打开核对 < 10 秒，"
      + "重算一致（链路 / 方案版本逐条对上），记账 = 重算 = 逐条按 手数 × 1.00 算的合计")
  void reviewSpreadItemsInTime() {
    int logins = 3_000;
    int deals = 20_000;
    long[] bottoms = {w.c, w.b, w.d};
    long[] chains = {w.chainC, w.chainB, w.chainD};
    long pv = jdbc.queryForObject("SELECT id FROM plan_version WHERE plan_id = ? AND version_no = 1", Long.class, w.plan);
    List<Long> owners = new ArrayList<>();
    for (int i = 0; i < 30; i++) owners.add(newCustomer());
    long loginBase = SEQ.getAndAdd(logins + 10L) + 1;
    LocalDateTime at = LocalDateTime.now();
    for (int from = 0; from < logins; from += 1000) {
      int to = Math.min(logins, from + 1000);
      StringBuilder acct = new StringBuilder();
      StringBuilder grp = new StringBuilder();
      StringBuilder attr = new StringBuilder();
      List<Object> a1 = new ArrayList<>();
      List<Object> a2 = new ArrayList<>();
      List<Object> a3 = new ArrayList<>();
      for (int k = from; k < to; k++) {
        String sep = k == from ? "" : ", ";
        acct.append(sep).append("(?, ?, ?, 100, 0, 0, 'ACTIVE', ?)");
        a1.addAll(List.of(loginBase + k, owners.get(k % owners.size()), w.group, at));
        grp.append(sep).append("(?, NULL, ?, NULL, NULL)");
        a2.addAll(List.of(loginBase + k, w.group));
        attr.append(sep).append("(?, ?, NULL, NULL, 'TEST', ?)");
        a3.addAll(List.of(loginBase + k, bottoms[k % 3], at));
      }
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES " + acct, a1.toArray());
      jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES " + grp, a2.toArray());
      jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES " + attr, a3.toArray());
    }
    // 成交副本、A 的明细：抄 budi 那笔（同一时刻、同一张已入账日结单），改成交号、账号、产品、手数、金额、链路版本
    long srcDeal = jdbc.queryForObject("SELECT MIN(deal) FROM commission_item WHERE ib_id = ? AND server_day = ?", Long.class, w.a, java.sql.Date.valueOf(day));
    long srcItem = jdbc.queryForObject("SELECT id FROM commission_item WHERE ib_id = ? AND deal = ?", Long.class, w.a, srcDeal);
    long dealBase = SEQ.getAndAdd(deals + 10L) + 1;
    BigDecimal expected = jdbc.queryForObject("SELECT SUM(amount) FROM commission_item WHERE ib_id = ? AND server_day = ?", BigDecimal.class, w.a, java.sql.Date.valueOf(day));
    String dealCols = colsExcept("deal_copy", "login", "symbol", "symbol_group", "volume_raw", "volume_closed_raw");
    String itemCols = colsExcept("commission_item", "login", "symbol", "symbol_group", "volume_raw", "amount", "chain_version_id", "plan_version_id");
    for (int from = 0; from < deals; from += 1000) {
      int to = Math.min(deals, from + 1000);
      StringBuilder rows = new StringBuilder();
      List<Object> args = new ArrayList<>();
      for (int k = from; k < to; k++) {
        boolean eur = k % 2 == 0;
        long volume = 1000L * (1 + k % 37);
        BigDecimal amount = BigDecimal.valueOf(volume).multiply(new BigDecimal("1.00")).divide(BigDecimal.valueOf(10_000)).setScale(2, java.math.RoundingMode.HALF_UP);
        expected = expected.add(amount);
        int login = k % logins;
        rows.append(k == from ? "" : ", ").append("ROW(?, ?, ?, ?, ?, ?, ?)");
        args.addAll(List.of(dealBase + k, loginBase + login, eur ? w.eur : w.gbp, eur ? "Forex\\Major" : "", volume, amount, chains[login % 3]));
      }
      String v = "(VALUES " + rows + ") AS v(deal, login, symbol, symbol_group, volume, amount, chain_version_id)";
      List<Object> dealArgs = new ArrayList<>(args);
      dealArgs.add(srcDeal);
      jdbc.update("INSERT INTO deal_copy (deal, login, symbol, symbol_group, volume_raw, volume_closed_raw, " + dealCols + ") SELECT v.deal, v.login, v.symbol,"
          + " v.symbol_group, v.volume, v.volume, " + prefixed(dealCols, "s") + " FROM " + v + " JOIN deal_copy s ON s.deal = ?", dealArgs.toArray());
      List<Object> itemArgs = new ArrayList<>(args);
      itemArgs.add(srcItem);
      jdbc.update("INSERT INTO commission_item (deal, login, symbol, symbol_group, volume_raw, amount, chain_version_id, plan_version_id, " + itemCols + ")"
          + " SELECT v.deal, v.login, v.symbol, v.symbol_group, v.volume, v.amount, v.chain_version_id, " + pv + ", " + prefixed(itemCols, "s") + " FROM " + v
          + " JOIN commission_item s ON s.id = ?", itemArgs.toArray());
    }
    assertThat(count("SELECT COUNT(DISTINCT i.login) FROM commission_item i WHERE i.ib_id = ? AND i.deal >= ?", w.a, dealBase)).isEqualTo(logins);
    assertThat(count("SELECT COUNT(DISTINCT chain_version_id) FROM commission_item WHERE ib_id = ? AND deal >= ?", w.a, dealBase)).isEqualTo(3);

    BigDecimal balance = wallet(w.aCust, "COMMISSION")[0];
    assertThat(balance).isGreaterThanOrEqualTo(new BigDecimal("1.00"));
    CommissionWithdrawalRepo.Row r = service.submit(w.aCust, new BigDecimal("1.00"), "rq-" + next(), "127.0.0.1");
    claim(f1, r);
    long t0 = System.nanoTime();
    Map<String, Object> page = open(r);
    long reviewMs = (System.nanoTime() - t0) / 1_000_000;
    System.out.println("[B214 真实分布] 明细 " + page.get("itemCount") + " 条、账号 " + logins + " 个、链底 3 个：打开核对（含全部重算）" + reviewMs + " ms");
    Map<String, Object> rc = (Map<String, Object>) page.get("recompute");
    String money = expected.setScale(2).toPlainString();
    assertThat(page.get("itemCount")).isEqualTo(deals + count("SELECT COUNT(*) FROM commission_item WHERE ib_id = ? AND server_day = ? AND deal < ?", w.a,
        java.sql.Date.valueOf(day), dealBase));
    assertThat(rc).containsEntry("status", "SAME").containsEntry("booked", money).containsEntry("recomputed", money).containsEntry("diff", "0.00")
        .containsEntry("incomplete", 0);
    assertThat((List<?>) rc.get("mismatches")).isEmpty();
    assertThat((List<String>) page.get("red")).doesNotContain("RECOMPUTE", "UNVERIFIABLE");
    assertThat(reviewMs).as("打开核对（真实分布 2 万条全部重算）要在请求超时之前很早完成").isLessThan(REVIEW_LIMIT_MS);
  }

  /** 这张表除 id、deal、生成列和给出的列以外的列 */
  String colsExcept(String table, String... drop) {
    List<String> out = new ArrayList<>(List.of(cols(table).split(", ")));
    out.removeAll(List.of(drop));
    return String.join(", ", out);
  }

  @Test
  @DisplayName("#96 审查 🟡1：明细超过 5 万条不重算 → \"无法核对\"算红项（UNVERIFIABLE），不写说明通过 409 APPROVE_NOTE_REQUIRED，写了说明才过")
  void tooManyIsRed() {
    copyItems(50_000, false);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    Map<String, Object> page = open(r);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "TOO_MANY");
    assertThat((List<String>) page.get("red")).contains("UNVERIFIABLE");
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    assertThat(status(r)).isEqualTo("PENDING");
    approve(f1, r, "明细太多，已抽查");
    assertThat(status(r)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("#96 审查：只读重算不产生任何写入——打开核对（含重算每条明细）前后 mt_alert、发件箱、员工 / 客户站内信、审计的行数不变（只多一行核对快照）")
  void recomputeWritesNothing() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    incompleteGroup(); // 再让重算走到"数据不全"的分支（#97 之后这里会碰到不完整提醒的代码）
    String[] tables = {"mt_alert", "mail_outbox", "staff_notice", "customer_notice", "audit_log", "commission_item", "deal_calc"};
    List<Integer> before = java.util.Arrays.stream(tables).map(t -> count("SELECT COUNT(*) FROM " + t)).toList();
    Map<String, Object> page = open(r);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("incomplete", 2);
    assertThat(java.util.Arrays.stream(tables).map(t -> count("SELECT COUNT(*) FROM " + t)).toList()).as("表 %s", List.of(tables)).isEqualTo(before);
  }

  @Test
  @DisplayName("#96 审查：重算时数据不全（账号在成交时刻没有组段）→ 算\"无法核对\"（UNVERIFIABLE），不算\"重算不一致\"；通过要写说明")
  void incompleteIsUnverifiable() {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    claim(f1, r);
    incompleteGroup();
    Map<String, Object> page = open(r);
    assertThat((Map<String, Object>) page.get("recompute")).containsEntry("status", "INCOMPLETE").containsEntry("incomplete", 2);
    assertThat((List<String>) page.get("red")).containsExactly("UNVERIFIABLE");
    assertThat(code(() -> approve(f1, r, null))).isEqualTo("APPROVE_NOTE_REQUIRED");
    approve(f1, r, "组段补录中，已人工核对");
    assertThat(status(r)).isEqualTo("DONE");
  }

  /** 让 budi 的账号在成交时刻没有组段：已有的段都挪到 9000 年起，没有段的补一条 9000 年起的 */
  void incompleteGroup() {
    long login = jdbc.queryForObject("SELECT MIN(login) FROM commission_item WHERE ib_id = ? AND server_day = ?", Long.class, w.c, java.sql.Date.valueOf(day));
    LocalDateTime far = LocalDateTime.of(9000, 1, 1, 0, 0); // 用例的成交时刻往后挪了几十年，起点要比它晚
    if (jdbc.update("UPDATE account_group_log SET effective_from_mt5_utc = ? WHERE login = ?", far, login) == 0) {
      jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc) VALUES (?, NULL, 'later', ?)", login, far);
    }
  }

  @Test
  @DisplayName("AC-11-65 / AC-38-06 持仓 < 60 秒按笔数：开仓 10 秒后平的 1 笔、2 分钟 / 100 秒 / 5 分钟的 3 笔、开仓不在成交副本里的 1 笔 → 25%（1 / 4 笔），不标红")
  void shortHoldRatio() {
    List<CommissionCalcMt5Fake.Deal> closes = new ArrayList<>();
    for (int i = 0; i < 5; i++) closes.add(out(w.budi, clock.instant().minusSeconds(200 - i * 10L), w.eur, 10_000));
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
    long[] held = {10, 120, 100, 300};
    for (int i = 0; i < 4; i++) openFor(closes.get(i), held[i]);
    LocalDate d2 = ServerTime.serverDay(closes.get(0).time());
    clock.set(ServerTime.toUtc(d2.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
    assertThat(settle.settle(d2).outcome()).isEqualTo(SettlementOps.Outcome.DONE);
    CommissionWithdrawalRepo.Row r = submit("10.00");
    Map<String, Object> an = (Map<String, Object>) review.review(r.id(), d2.plusDays(1)).get("anomalies");
    assertThat((Map<String, Object>) an.get("shortHold")).containsEntry("short", 1).containsEntry("total", 4).containsEntry("pct", 25).containsEntry("red", false);
  }

  /** 给这笔平仓补一笔开仓成交（同一持仓、早 seconds 秒；只追加进成交副本，不进待算） */
  void openFor(CommissionCalcMt5Fake.Deal close, long seconds) {
    Instant t = close.time().minusSeconds(seconds);
    jdbc.update("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day,"
        + " symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, ?, ?, 0, 0, 10000, 0, ?, ?, 2, ?, 'Forex\\\\Major', ?, JSON_OBJECT())", next(), close.login(),
        close.deal(), close.symbol(), ServerTime.toWall(t), LocalDateTime.ofInstant(t, ZoneOffset.UTC), java.sql.Date.valueOf(ServerTime.serverDay(t)),
        LocalDateTime.ofInstant(t, ZoneOffset.UTC));
  }

  // ------------------------------------------------------------------ 只能一个（契约 G 的三条；闸门 + data_lock_waits）

  @Test
  @DisplayName("AC-11-59 真并发：C 的 10.00、2.00 两张，F1、F2 各领一张同时通过 → 都完成，佣金钱包 0 / 冻结 0，主钱包 +12.00，流水 4 条")
  void twoApprovalsAtOnce() throws Exception {
    CommissionWithdrawalRepo.Row a = submit("10.00");
    CommissionWithdrawalRepo.Row b = submit("2.00");
    claim(f1, a);
    claim(f2, b);
    open(a);
    open(b);
    List<Future<String>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      fs = List.of(pool.submit(call(() -> code(() -> approve(f1, a, null)))), pool.submit(call(() -> code(() -> approve(f2, b, null)))));
      g.await(2, fs);
    }
    assertThat(List.of(fs.get(0).get(20, TimeUnit.SECONDS), fs.get(1).get(20, TimeUnit.SECONDS))).containsExactly("OK", "OK");
    assertThat(status(a)).isEqualTo("DONE");
    assertThat(status(b)).isEqualTo("DONE");
    assertThat(commission()).containsExactly(new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"));
    assertThat(main()[0]).isEqualByComparingTo("12.00");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id IN (?, ?) AND kind IN ('SETTLE', 'CREDIT')", a.id(), b.id())).isEqualTo(4);
  }

  @Test
  @DisplayName("契约 G 真并发：IB 撤回和财务领取同时 → 只一个成功（另一个 409），钱和单子状态对得上")
  void cancelVsClaim() throws Exception {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    List<Future<String>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      fs = List.of(pool.submit(call(() -> code(() -> service.cancel(w.cCust, r.requestId(), "127.0.0.1")))), pool.submit(call(() -> code(() -> claim(f1, r)))));
      g.await(2, fs);
    }
    List<String> got = List.of(fs.get(0).get(20, TimeUnit.SECONDS), fs.get(1).get(20, TimeUnit.SECONDS));
    assertThat(got).containsOnlyOnce("OK");
    if ("OK".equals(got.get(0))) {
      assertThat(status(r)).isEqualTo("WITHDRAWN");
      assertThat(commission()[1]).isEqualByComparingTo("0.00");
    } else {
      assertThat(status(r)).isEqualTo("PENDING");
      assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r))).isEqualTo("CLAIMED");
      assertThat(commission()[1]).isEqualByComparingTo("10.00");
    }
  }

  @Test
  @DisplayName("契约 G 真并发：同一请求编号双击（两个请求同时提交）→ 只有一张提佣单、只冻结一次，两个请求拿回同一张")
  void doubleClick() throws Exception {
    String rid = "rq-" + next();
    List<Future<Long>> fs;
    try (Gate g = Gate.wallets(env, w.cCust)) {
      Callable<Long> one = () -> service.submit(w.cCust, new BigDecimal("10.00"), rid, "127.0.0.1").id();
      fs = List.of(pool.submit(one), pool.submit(one));
      g.await(2, fs);
    }
    assertThat(fs.get(0).get(20, TimeUnit.SECONDS)).isEqualTo(fs.get(1).get(20, TimeUnit.SECONDS));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW' AND request_id = ?", w.cCust, rid)).isEqualTo(1);
    assertThat(commission()[1]).isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("规则 15 闸门（crm-arch-plainread#2 修 #2）：IB 撤回的事务里第一句就是锁客户行——审批单在事务外定位、处理器不再先普通读提佣单；"
      + "等客户行锁期间别人提交的改动，锁后的普通读看得到")
  void cancelSnapshotAfterLock() throws Exception {
    CommissionWithdrawalRepo.Row r = submit("10.00");
    Reviewer marker = finance("标记旧", null);
    List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    org.mockito.Mockito.doAnswer(inv -> {
      Object o = inv.callRealMethod();
      seen.add(jdbc.queryForObject("SELECT name FROM staff WHERE id = ?", String.class, marker.staffId()));
      return o;
    }).when(approvalRepo).lockForUpdate(org.mockito.ArgumentMatchers.anyLong());
    Future<String> f;
    try (Gate g = Gate.customer(env, w.cCust)) {
      f = pool.submit(call(() -> code(() -> service.cancel(w.cCust, r.requestId(), "127.0.0.1"))));
      g.await(1, List.of(f));
      try (PreparedStatement ps = g.conn.prepareStatement("UPDATE staff SET name = ? WHERE id = ?")) {
        ps.setString(1, "标记新");
        ps.setLong(2, marker.staffId());
        ps.executeUpdate();
      }
      g.conn.commit();
    }
    assertThat(f.get(20, TimeUnit.SECONDS)).isEqualTo("OK");
    assertThat(status(r)).isEqualTo("WITHDRAWN");
    assertThat(seen).as("锁审批单后读标记：读到闸门提交的新值（快照晚于加锁）").isNotEmpty().allMatch("标记新"::equals);
  }

  static <T> Callable<T> call(Supplier<T> s) {
    return s::get;
  }

  /** 闸门：另开一条连接（迁移账号，能读 data_lock_waits）锁住这位客户的两只钱包，等应用里的请求排到锁上再放开 */
  static final class Gate implements AutoCloseable {
    final Environment env;
    final Connection conn;

    private Gate(Environment env, Connection conn) {
      this.env = env;
      this.conn = conn;
    }

    static Connection connect(Environment env) throws SQLException {
      return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
          env.getProperty("spring.flyway.password", ""));
    }

    /** 锁住客户行（提佣审批处理器的第一把锁） */
    static Gate customer(Environment env, long customer) throws SQLException {
      Connection c = connect(env);
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, customer);
        ps.executeQuery().close();
      }
      return new Gate(env, c);
    }

    static Gate wallets(Environment env, long customer) throws SQLException {
      Connection c = connect(env);
      c.setAutoCommit(false);
      try (PreparedStatement ps = c.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? ORDER BY id FOR UPDATE")) {
        ps.setLong(1, customer);
        ps.executeQuery().close();
      }
      return new Gate(env, c);
    }

    /** 在等锁的事务数（任何锁：闸门的钱包行，或者排在前一个请求刚插入的唯一键后面） */
    long waiting() throws SQLException {
      try (Connection c = connect(env); Statement st = c.createStatement();
          ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
        rs.next();
        return rs.getLong(1);
      }
    }

    /** 等到 n 个请求都在等锁；有请求没排队就做完了或 20 秒没到位 → 失败（没排上队就测不出并发） */
    void await(int n, List<? extends Future<?>> tasks) throws Exception {
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (true) {
        if (waiting() >= n) return;
        for (Future<?> f : tasks) if (f.isDone()) throw new AssertionError("有请求没在锁上排队就做完了：" + f.get());
        if (System.nanoTime() > end) throw new AssertionError("20 秒内没有 " + n + " 个请求在等锁（现在 " + waiting() + " 个）");
        Thread.sleep(20);
      }
    }

    @Override
    public void close() throws SQLException {
      try {
        conn.rollback();
      } finally {
        conn.close();
      }
    }
  }
}
