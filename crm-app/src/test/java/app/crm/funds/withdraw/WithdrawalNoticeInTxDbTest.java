package app.crm.funds.withdraw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.arch.TestRows;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.WithdrawalPayoutApply;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.Wallets;
import app.crm.notify.api.TemplateKey;
import app.crm.payment.api.TopUpPayout;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 资金 1 / 通知 1 第一步：出金的三处客户通知（已提交、财务退回、恢复核对的已付 / 终态失败）的站内信和发件箱，和业务同一事务写。
 * 以前是业务事务提交之后另开事务写（{@link Customers#inOwnTxLocked}），提交后连不上库、进程被杀，钱动了、客户收不到通知。
 *
 * <p>三条：
 * <ol>
 *   <li>业务提交了 → 站内信、发件箱都在。"提交之后连不上库"用 {@code inOwnTxLocked} 抛错模拟：改回提交后再写，这几条都红；</li>
 *   <li>业务事务回滚 → 站内信、发件箱都没有（外面包一层事务、最后回滚）；</li>
 *   <li>站内信写失败 → 业务整个回滚（不再吞掉错误、钱动了通知没写）。</li>
 * </ol>
 * <p>第二步（同一套三条）：TopUP 回调 / 查询那条路的"已完成"、"再查仍是拒绝 → 退回钱包"（以前事务里吞错），审批驳回（以前事务里吞错）。
 * 回调那条另核幂等：写失败回滚后同一笔回调再来一次，站内信、发件箱各只 1 条，再重复一次也不多。回调入口（{@code TopUpCallbackService}）调的就是
 * {@link WithdrawalPayoutApply#apply}，这里直接调它；"再查一次"的 TopUP 查询用替身回固定结果（不连真实外部系统）。
 * "已完成"会写业绩事件（只增表），提交只在外层回滚的事务里做。
 * 钱包换成不记流水的替身（读回固定余额）：流水是只增表，记了这个类造的客户就删不掉（LeftoverRowsGuard，同 {@link WithdrawalRefundDispatchRaceDbTest}）。
 * 恢复核对"已付"会写业绩事件（只增表），只在外层回滚的事务里做。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-withdrawal-notice-in-tx")
@ActiveProfiles("test")
@Import(WithdrawalNoticeInTxDbTest.Config.class)
@ExtendWith(TestRows.CleanupAfterClass.class)
class WithdrawalNoticeInTxDbTest {
  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";

  @TestConfiguration
  static class Config {
    /** 余额固定 1000（读回），冻结 / 解冻 / 结算不记流水；其余照真的 */
    @Bean
    @Primary
    WalletOps noLedgerWallet(@Qualifier("walletOpsImpl") WalletOps real) {
      return new WalletOps() {
        State fixed() {
          return new State(new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        @Override public State credit(long c, String k, BigDecimal a, Long f) { return real.credit(c, k, a, f); }
        @Override public State freeze(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State unfreeze(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State settleFrozen(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State claw(long c, String k, BigDecimal a, Long f) { return real.claw(c, k, a, f); }
        @Override public State debit(long c, String k, BigDecimal a, Long f) { return real.debit(c, k, a, f); }
        @Override public State read(long c, String k) { return fixed(); }
      };
    }
  }

  @MockitoSpyBean Customers customers;
  @MockitoSpyBean TopUpPayout topUp;
  @Autowired WithdrawalPayoutApply apply;
  @Autowired ApprovalCenter center;
  @Autowired WithdrawalPayoutService service;
  @Autowired RestoreCheckService restoreCheck;
  @Autowired Wallets wallets;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager txm;

  long customerId;
  String email;

  @BeforeEach
  void setUp() {
    reset(customers, topUp);
    email = "wdr-notice-" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "出金通知", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 31, 2, 0)));
    wallets.createBoth(customerId);
  }

  @AfterEach
  void tearDown() {
    reset(customers, topUp);
    jdbc.update("DELETE FROM restore_state");
    // 没走完的单收尾成已完成（同 WithdrawalRefundDispatchRaceDbTest），不留在途单
    jdbc.update("UPDATE fund_tx SET status='DONE' WHERE customer_id=? AND status IN ('PAYING','PAYOUT_UNKNOWN','PENDING_FIN_CONFIRM')", customerId);
  }

  /** 模拟"业务提交之后连不上库"：提交后另开事务写站内信的那条路一走就失败 */
  void afterCommitWritesFail() {
    doThrow(new DataAccessResourceFailureException("提交之后连不上库（测试注入）")).when(customers).inOwnTxLocked(anyLong(), any());
  }

  static AdminContext finance() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05", "ZJ-06"), "127.0.0.1", null, false, "ALL", Set.of());
  }

  long notices() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-14'", Long.class, customerId);
  }

  long mails(TemplateKey key) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr=? AND kind=?", Long.class, email, key.kind);
  }

  String status(long id) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id);
  }

  /** 付款中、TopUP 状态失败（可以退回）、5 分钟前转的付款中 */
  long payingRefundable() {
    return fundTx("PAYING", "FAILED");
  }

  long fundTx(String status, String payoutState) {
    String no = "WNT" + System.nanoTime();
    LocalDateTime at = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(5);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, payout_state, created_at, updated_at,"
        + " paying_since_utc) VALUES (?, 'WITHDRAW', ?, ?, 10.00, 'MAIN', 'TRC20', ?, ?, ?, ?, ?)", no, status, customerId, TRON_ADDRESS, payoutState, at, at, at);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no=?", Long.class, no);
  }

  /** 恢复数据待确认（恢复命令时刻 = 1 小时前），一张待财务确认的出金单 */
  long pendingFinConfirm() {
    LocalDateTime restored = LocalDateTime.now(ZoneOffset.UTC).minusHours(1);
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)", restored, restored.minusHours(1));
    return fundTx("PENDING_FIN_CONFIRM", "FAILED");
  }

  static String checkedAt() {
    return ServerTime.toWall(Instant.now().minusSeconds(120)).toString();
  }

  // ---- ① 业务提交了 → 站内信、发件箱都在（提交后另开事务写的路一走就失败） ----

  @Test
  @DisplayName("提交出金：建单提交后站内信、\"已提交\"邮件都在发件箱里；提交后另开事务写的路失败也不影响")
  void submitCommitted() {
    afterCommitWritesFail();
    WithdrawalPayoutOps.View v = service.submit(customerId, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), UUID.randomUUID().toString());
    assertThat(status(v.id())).isEqualTo("PENDING");
    assertThat(notices()).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_SUBMITTED)).isEqualTo(1);
  }

  @Test
  @DisplayName("财务退回钱包：退回提交后站内信、\"财务退回\"邮件都在；提交后另开事务写的路失败也不影响")
  void refundCommitted() {
    long id = payingRefundable();
    afterCommitWritesFail();
    service.refund(id, "通知同事务", null, finance());
    assertThat(status(id)).isEqualTo("REFUNDED");
    assertThat(notices()).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REFUNDED)).isEqualTo(1);
  }

  @Test
  @DisplayName("恢复核对\"终态失败\"：结论提交后退回站内信在（这条只发站内信、不发邮件）；提交后另开事务写的路失败也不影响")
  void restoreFailedCommitted() {
    long id = pendingFinConfirm();
    afterCommitWritesFail();
    restoreCheck.verdict(id, "FAILED", "截图 failed.png", checkedAt(), null, null, finance());
    assertThat(status(id)).isEqualTo("REFUNDED");
    assertThat(notices()).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REFUNDED)).isZero();
  }

  @Test
  @DisplayName("恢复核对\"已付\"：结论事务里（提交前）站内信、\"出金完成\"邮件已经写了；外层回滚后都没有（业绩事件是只增表，不真提交）")
  void restorePaidInSameTx() {
    long id = pendingFinConfirm();
    afterCommitWritesFail();
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      restoreCheck.verdict(id, "PAID", "TopUP W-001", checkedAt(), "0xnoticeintx", null, finance());
      assertThat(status(id)).isEqualTo("DONE");
      assertThat(notices()).isEqualTo(1);
      assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isEqualTo(1);
      s.setRollbackOnly();
    });
    assertThat(status(id)).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(notices()).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isZero();
  }

  // ---- ② 业务事务回滚 → 站内信、发件箱都没有 ----

  @Test
  @DisplayName("财务退回的事务回滚：单子还是付款中，站内信、发件箱都没有")
  void refundRolledBack() {
    long id = payingRefundable();
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      service.refund(id, "回滚", null, finance());
      s.setRollbackOnly();
    });
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(notices()).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REFUNDED)).isZero();
  }

  // 提交出金不能包进外层事务（ensureBoth 只许在事务外调），它的"回滚就都没有"由下面 submitNoticeFailsRollsBack 证明

  // ---- ③ 站内信写失败 → 业务整个回滚（不吞错） ----

  @Test
  @DisplayName("财务退回时站内信写失败：退回整个回滚，单子还是付款中、没有邮件（拒绝类核副作用）")
  void refundNoticeFailsRollsBack() {
    long id = payingRefundable();
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(customers)
        .addNotice(anyLong(), any(), any(), any(), any(), any());
    assertThatThrownBy(() -> service.refund(id, "写失败", null, finance())).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(jdbc.queryForObject("SELECT refunded_at_utc IS NULL FROM fund_tx WHERE id=?", Boolean.class, id)).isTrue();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REFUNDED)).isZero();
  }

  @Test
  @DisplayName("提交出金时站内信写失败：提交整个回滚，没有出金单、没有邮件")
  void submitNoticeFailsRollsBack() {
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(customers)
        .addNotice(anyLong(), any(), any(), any(), any(), any());
    assertThatThrownBy(() -> service.submit(customerId, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), UUID.randomUUID().toString()))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND type='WITHDRAW'", Long.class, customerId)).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_SUBMITTED)).isZero();
  }

  long checks(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM restore_payout_check WHERE fund_tx_id=?", Long.class, id);
  }

  long audits(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND action='核对结论'", Long.class, String.valueOf(id));
  }

  @Test
  @DisplayName("#341 审查 crm-review#68 🟡1：恢复核对\"终态失败\"时站内信写失败 → 结论整个回滚：单子还是待财务确认、没有核对记录、没有\"核对结论\"审计")
  void restoreFailedNoticeFailsRollsBack() {
    long id = pendingFinConfirm();
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(customers)
        .addNotice(anyLong(), any(), any(), any(), any(), any());
    assertThatThrownBy(() -> restoreCheck.verdict(id, "FAILED", "截图 failed.png", checkedAt(), null, null, finance()))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(id)).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(jdbc.queryForObject("SELECT refunded_at_utc IS NULL FROM fund_tx WHERE id=?", Boolean.class, id)).isTrue();
    assertThat(checks(id)).isZero();
    assertThat(audits(id)).isZero();
    assertThat(notices()).isZero();
  }

  @Test
  @DisplayName("#341 审查 crm-review#68 🟡1：恢复核对\"已付\"时站内信写失败 → 结论整个回滚：单子还是待财务确认、没有交易哈希、没有核对记录、没有邮件")
  void restorePaidNoticeFailsRollsBack() {
    long id = pendingFinConfirm();
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(customers)
        .addNotice(anyLong(), any(), any(), any(), any(), any());
    assertThatThrownBy(() -> restoreCheck.verdict(id, "PAID", "TopUP W-002", checkedAt(), "0xnoticefails", null, finance()))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(id)).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(jdbc.queryForObject("SELECT paid_raw IS NULL FROM fund_tx WHERE id=?", Boolean.class, id)).isTrue();
    assertThat(checks(id)).isZero();
    assertThat(audits(id)).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isZero();
  }

  // ================================================================== 第二步：TopUP 回调 / 查询、审批驳回

  /** 付款中、有付款编号的出金单（回调按付款编号找单） */
  String payingWithPayoutNo() {
    long id = fundTx("PAYING", "PAYING");
    String no = "WPN" + System.nanoTime();
    jdbc.update("UPDATE fund_tx SET payout_no=?, payout_attempt=1 WHERE id=?", no, id);
    return no;
  }

  long idOf(String payoutNo) {
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE payout_no=?", Long.class, payoutNo);
  }

  long notices(String titleZh) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-14' AND title_zh=?", Long.class, customerId, titleZh);
  }

  void noticeFails() {
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(customers)
        .addNotice(eq(customerId), eq("E-14"), any(), any(), any(), any());
  }

  /** "回调说拒绝"之后再查一次 TopUP：回的还是拒绝 */
  void queryStillRejected(String payoutNo) {
    doReturn(new TopUpPayout.PayoutResponse(200, "rejected", payoutNo, null, "risk", null, false, TRON_ADDRESS, "tron", new BigDecimal("10.00")))
        .when(topUp).queryWithdrawal(payoutNo);
  }

  @Test
  @DisplayName("#347 审查 crm-review#78 🟡2：查询一轮两张单都查到拒绝，第一张写站内信失败 → 只有这张回滚（还是付款中），第二张照样退回、站内信 1 条；第一张记一条高级提醒；下一轮第一张也退回、不再多记提醒")
  void queryRoundOneFailsOthersGoOn() {
    String no1 = payingWithPayoutNo();
    String no2 = payingWithPayoutNo();
    long id1 = idOf(no1);
    long id2 = idOf(no2);
    queryStillRejected(no1);
    queryStillRejected(no2);
    String key1 = WithdrawalPayoutService.QUERY_FAILED_ALERT + ":" + id1;
    try {
      // 只让第一次写失败（候选按 id 升序，第一张先处理）
      doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).doCallRealMethod().when(customers)
          .addNotice(eq(customerId), eq("E-14"), any(), any(), any(), any());
      service.queryRound();
      assertThat(status(id1)).as("第一张回滚：还是付款中").isEqualTo("PAYING");
      assertThat(status(id2)).as("第二张不受影响").isEqualTo("REFUNDED");
      assertThat(notices("出金已退回钱包")).isEqualTo(1);
      assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Long.class, key1)).as("第一张记一条高级提醒").isEqualTo(1);
      String txNo1 = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, id1);
      assertThat(jdbc.queryForObject("SELECT title_zh FROM mt_alert WHERE open_key = ?", String.class, key1)).as("crm-review#79 🟢：带单号").contains(txNo1);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, WithdrawalPayoutService.QUERY_FAILED_ALERT + ":" + id2))
          .isZero();

      reset(customers);
      service.queryRound();
      assertThat(status(id1)).as("下一轮再查就退回了").isEqualTo("REFUNDED");
      assertThat(notices("出金已退回钱包")).isEqualTo(2);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ?", Long.class, key1)).as("这一轮没出错，不再多记").isEqualTo(1);
    } finally {
      jdbc.update("DELETE FROM mt_alert WHERE open_key IN (?, ?)", key1, WithdrawalPayoutService.QUERY_FAILED_ALERT + ":" + id2);
    }
  }

  @Test
  @DisplayName("第二步·回调已完成：回调事务里站内信、\"出金完成\"邮件已经写了；外层回滚后单子还是付款中，站内信、发件箱都没有")
  void callbackCompletedInSameTx() {
    String no = payingWithPayoutNo();
    long id = idOf(no);
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      assertThat(apply.apply(no, "completed", "0xstep2done", null)).isTrue();
      assertThat(status(id)).isEqualTo("DONE");
      assertThat(notices("出金已完成")).isEqualTo(1);
      assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isEqualTo(1);
      s.setRollbackOnly();
    });
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(notices("出金已完成")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isZero();
  }

  @Test
  @DisplayName("第二步·回调已完成时站内信写失败：整个回滚（付款中、没有交易哈希、没有邮件）；同一笔回调再来一次 → 已完成、站内信和邮件各 1 条，再重复一次不多（业绩事件只增，外层回滚）")
  void callbackCompletedNoticeFailsThenRetryOnce() {
    String no = payingWithPayoutNo();
    long id = idOf(no);
    noticeFails();
    assertThatThrownBy(() -> apply.apply(no, "completed", "0xstep2retry", null)).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(jdbc.queryForObject("SELECT paid_raw IS NULL FROM fund_tx WHERE id=?", Boolean.class, id)).isTrue();
    assertThat(notices("出金已完成")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isZero();

    reset(customers);
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      assertThat(apply.apply(no, "completed", "0xstep2retry", null)).isTrue();
      assertThat(status(id)).isEqualTo("DONE");
      assertThat(notices("出金已完成")).isEqualTo(1);
      assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isEqualTo(1);
      assertThat(apply.apply(no, "completed", "0xstep2retry", null)).as("已完成的单再来同一笔回调不推进").isFalse();
      assertThat(notices("出金已完成")).isEqualTo(1);
      assertThat(mails(TemplateKey.CUST_WITHDRAW_COMPLETED)).isEqualTo(1);
      s.setRollbackOnly();
    });
  }

  @Test
  @DisplayName("第二步·回调拒绝（再查仍是拒绝）：外层回滚的那次站内信、邮件都没有、单子还是付款中；退回提交后站内信\"出金已退回钱包\"、\"出金已驳回\"邮件各 1 条")
  void callbackRejectedCommittedAndRolledBack() {
    String no = payingWithPayoutNo();
    long id = idOf(no);
    queryStillRejected(no);
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      assertThat(apply.apply(no, "rejected", null, "risk")).isTrue();
      assertThat(status(id)).isEqualTo("REFUNDED");
      assertThat(notices("出金已退回钱包")).isEqualTo(1);
      s.setRollbackOnly();
    });
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(notices("出金已退回钱包")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isZero();

    assertThat(apply.apply(no, "rejected", null, "risk")).isTrue();
    assertThat(status(id)).isEqualTo("REFUNDED");
    assertThat(notices("出金已退回钱包")).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isEqualTo(1);
  }

  @Test
  @DisplayName("第二步·回调拒绝时站内信写失败：整个回滚（付款中、付款状态不变、没有邮件）；同一笔回调再来一次 → 已退回、站内信和邮件各 1 条；再重复一次不多")
  void callbackRejectedNoticeFailsThenRetryOnce() {
    String no = payingWithPayoutNo();
    long id = idOf(no);
    queryStillRejected(no);
    noticeFails();
    assertThatThrownBy(() -> apply.apply(no, "rejected", null, "risk")).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(id)).isEqualTo("PAYING");
    assertThat(jdbc.queryForObject("SELECT payout_state FROM fund_tx WHERE id=?", String.class, id)).isEqualTo("PAYING");
    assertThat(notices("出金已退回钱包")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isZero();

    reset(customers);
    assertThat(apply.apply(no, "rejected", null, "risk")).isTrue();
    assertThat(status(id)).isEqualTo("REFUNDED");
    assertThat(notices("出金已退回钱包")).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isEqualTo(1);
    assertThat(apply.apply(no, "rejected", null, "risk")).as("已退回的单再来同一笔拒绝回调不推进").isFalse();
    assertThat(notices("出金已退回钱包")).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isEqualTo(1);
  }

  /** 审批人：一位在职员工，有 SP-01（看审批中心）、SP-05（审出金） */
  Reviewer reviewer() {
    String mail = "wdrn-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", mail, mail, "出金通知审批人", "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, mail);
    return new Reviewer(id, "出金通知审批人", mail, false, Set.of(Reviewer.VIEW_PERM, "SP-05"), null, "127.0.0.1");
  }

  void tx(Runnable body) {
    new TransactionTemplate(txm).executeWithoutResult(s -> body.run());
  }

  @Test
  @DisplayName("第二步·审批驳回：外层回滚的那次站内信、邮件都没有、单子还是待审批；驳回提交后站内信\"出金已驳回\"、\"出金已驳回\"邮件各 1 条")
  void approvalRejectCommittedAndRolledBack() {
    WithdrawalPayoutOps.View v = service.submit(customerId, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), UUID.randomUUID().toString());
    long aid = service.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    TransactionTemplate outer = new TransactionTemplate(txm);
    outer.executeWithoutResult(s -> {
      center.reject(r, aid, "资料需要补充");
      assertThat(notices("出金已驳回")).isEqualTo(1);
      s.setRollbackOnly();
    });
    assertThat(status(v.id())).isEqualTo("PENDING");
    assertThat(notices("出金已驳回")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isZero();

    tx(() -> center.reject(r, aid, "资料需要补充"));
    assertThat(status(v.id())).isEqualTo("REJECTED");
    assertThat(notices("出金已驳回")).isEqualTo(1);
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isEqualTo(1);
  }

  @Test
  @DisplayName("第二步·审批驳回时站内信写失败：驳回整个回滚（单子待审批、审批单还是已领取、没有驳回审计、没有邮件）")
  void approvalRejectNoticeFailsRollsBack() {
    WithdrawalPayoutOps.View v = service.submit(customerId, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), UUID.randomUUID().toString());
    long aid = service.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    noticeFails();
    assertThatThrownBy(() -> tx(() -> center.reject(r, aid, "资料需要补充"))).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(v.id())).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id=?", String.class, aid)).isEqualTo("CLAIMED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
    assertThat(notices("出金已驳回")).isZero();
    assertThat(mails(TemplateKey.CUST_WITHDRAW_REJECTED)).isZero();
    // 收尾：不再注入，驳回掉（不留在审单）
    reset(customers);
    tx(() -> center.reject(r, aid, "用例收尾"));
  }
}
