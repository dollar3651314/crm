package app.crm.rebate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.notify.api.TemplateKey;
import app.crm.rebate.api.CommissionCalcOps.Outcome;
import app.crm.rebate.api.SettlementOps;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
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
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 资金 1 / 通知 1 第二步（返佣 / IB）：日结 E-28、提佣 E-29 / E-30、IB 申请通过 E-22 的客户站内信和发件箱，和业务同一事务写。
 * 每条路三件事：提交了就都在；业务事务回滚就都没有；站内信写失败整个回滚。三条路放在一个用例里共用一套 World（World 插 chain_quota、算佣写 perf_event，
 * 都是只增表，造的客户删不掉，进存量名单；主会话 01-01 依 Amos 12-24 授权批准，行数能省就省）。
 * 钱包换成不记流水的替身（{@link Config}）：流水是只增表，记了这个类造的客户就删不掉（LeftoverRowsGuard，同 funds 的 WithdrawalNoticeInTxDbTest）。
 * 造数沿用契约 E（{@link CommissionCalcContractSupport}），年份和日结契约、提佣契约错开。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-notice-in-tx-rebate", "crm.approval.claim-minutes=1440"})
@ActiveProfiles("test")
@Import({CommissionCalcContractSupport.Config.class, SettlementContractTest.HookConfig.class, NoticeInTxRebateDbTest.Config.class})
@ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class NoticeInTxRebateDbTest extends CommissionCalcContractSupport {
  @TestConfiguration
  static class Config {
    /** 解冻时回的"还了佣金钱包欠款"（提佣驳回 / 撤回走 E-30 用）；默认 0 */
    static volatile BigDecimal repaid = BigDecimal.ZERO;

    /** 入账、冻结、解冻、结算都不记流水（读回固定余额）；欠款为 0，不写"还欠款"站内信 */
    @Bean
    @Primary
    WalletOps noLedgerWallet(@Qualifier("walletOpsImpl") WalletOps real) {
      return new WalletOps() {
        State fixed() {
          return new State(new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        @Override public State credit(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State freeze(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State unfreeze(long c, String k, BigDecimal a, Long f) {
          return new State(new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO, repaid, BigDecimal.ZERO);
        }
        @Override public State settleFrozen(long c, String k, BigDecimal a, Long f) { return fixed(); }
        @Override public State claw(long c, String k, BigDecimal a, Long f) { return real.claw(c, k, a, f); }
        @Override public State debit(long c, String k, BigDecimal a, Long f) { return real.debit(c, k, a, f); }
        @Override public State read(long c, String k) { return fixed(); }
      };
    }
  }

  @Autowired
  SettlementOps settle;
  @Autowired
  SettlementContractTest.IbHook ibHook;
  @MockitoSpyBean
  Customers spied;
  @Autowired
  Environment env;

  /** 和日结契约（3～42 年）、提佣契约（50～89 年）错开：90～129 年 */
  static final int YEARS = 90 + (int) (SEQ.get() / 1000 % 40);
  LocalDate day;

  @BeforeEach
  void setDay() {
    now = BASE.atZone(ZoneOffset.UTC).plusYears(YEARS).toInstant().plus(Duration.ofDays(DAY.getAndAdd(4)));
    clock.set(now);
    fixture.cursorAt(now.minus(Duration.ofMinutes(30)));
    day = ServerTime.serverDay(now);
    ibHook.action = ib -> {};
    clearDays(day.minusDays(1), day.plusDays(4));
  }

  @AfterEach
  void unstub() {
    reset(spied);
    ibHook.action = ib -> {};
    Config.repaid = BigDecimal.ZERO;
  }

  /** 同 SettlementContractTest#clearDays：用迁移账号删这几天的日闸、补拉记录和进这几天的明细 */
  void clearDays(LocalDate from, LocalDate to) {
    try (Connection c = connect()) {
      for (String t : List.of("day_gate", "settle_run", "refill_seen", "commission_item")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE " + ("commission_item".equals(t) ? "settle_day" : "server_day") + " BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(from));
          ps.setDate(2, Date.valueOf(to));
          ps.executeUpdate();
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  Connection connect() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", ""));
  }

  void at(LocalDate d, int h, int m) {
    clock.set(ServerTime.toUtc(d.atTime(h, m), ServerTime.Pass.FIRST));
  }

  /** budi 两笔 1.00 手 → C 12.00 / B 6.00 / A 2.00（待结算） */
  void twoDeals() {
    out(w.budi, now.minusSeconds(400), w.eur, 10_000);
    out(w.budi, now.minusSeconds(300), w.eur, 10_000);
    assertThat(ops.runRound().outcome()).isEqualTo(Outcome.DONE);
  }

  int count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Integer.class, args);
  }

  int noticesE28(long customer) {
    return count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-28'", customer);
  }

  int mails(long customer, TemplateKey key) {
    return count("SELECT COUNT(*) FROM mail_outbox o JOIN customer c ON c.email = o.to_addr WHERE c.id = ? AND o.kind = ?", customer, key.kind);
  }

  // ------------------------------------------------------------------ 三条路共用一套 World（名单行数能省就省：World 插 chain_quota、算佣写 perf_event，都是只增表）

  @Test
  @DisplayName("资金 1 / 通知 1 第二步：日结 E-28、提佣 E-29 / E-30、IB 申请通过 E-22——提交了就都在、业务回滚就都没有、站内信写失败整个回滚（共用一套 World）")
  void allPaths() {
    settlementE28();
    commissionWithdrawal();
    ibApplyApproved();
  }

  /**
   * 日结 E-28：① C 的日结事务写完 E-28 之后失败 → 整个回滚，C 没有 E-28、没有邮件（以前提交后另发，这里走不到）；
   * ② C 的 E-28 站内信写失败 → C 这一天整个回滚（没有日结单、明细留在待结算、没有佣金入账单），A 照常入账、E-28 和邮件都在，闸不关；
   * ③ 修好后下一轮结掉 C，E-28 和邮件各 1 条，A 不再发
   */
  void settlementE28() {
    twoDeals();
    ibHook.action = ib -> {
      if (ib == w.c) throw new IllegalStateException("模拟：写完通知之后这个 IB 的事务失败");
    };
    at(day.plusDays(1), 0, 20);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.UNSETTLED);
    assertThat(settle.of(w.c, day)).as("① C 的事务回滚了：没有日结单").isEmpty();
    assertThat(noticesE28(w.cCust)).as("① 业务回滚 → 没有 E-28").isZero();
    assertThat(mails(w.cCust, TemplateKey.CUST_COMMISSION_SETTLED)).isZero();
    assertThat(settle.of(w.a, day)).isPresent();
    assertThat(noticesE28(w.aCust)).as("A 提交了 → E-28 在").isEqualTo(1);
    assertThat(mails(w.aCust, TemplateKey.CUST_COMMISSION_SETTLED)).isEqualTo(1);

    ibHook.action = ib -> {};
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(spied).addNotice(eq(w.cCust), eq("E-28"), any(), any(), any(), any());
    at(day.plusDays(1), 0, 21);
    assertThat(settle.settle(day).outcome()).isEqualTo(SettlementOps.Outcome.UNSETTLED);
    assertThat(settle.of(w.c, day)).as("② 写失败整个回滚：没有日结单").isEmpty();
    assertThat(count("SELECT COUNT(*) FROM commission_item WHERE ib_id = ? AND settle_day = ? AND status = 'PENDING'", w.c, Date.valueOf(day))).isEqualTo(2);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_IN'", w.cCust)).isZero();
    assertThat(noticesE28(w.cCust)).isZero();
    assertThat(mails(w.cCust, TemplateKey.CUST_COMMISSION_SETTLED)).isZero();
    assertThat(jdbc.queryForObject("SELECT status FROM day_gate WHERE server_day = ?", String.class, Date.valueOf(day))).isEqualTo("CLOSING");

    reset(spied);
    at(day.plusDays(1), 0, 22);
    assertThat(settle.runDue()).anySatisfy(x -> assertThat(x).isEqualTo(new SettlementOps.Run(SettlementOps.Outcome.DONE, day, 1, 0)));
    assertThat(settle.of(w.c, day).orElseThrow().amount()).isEqualByComparingTo("12.00");
    assertThat(noticesE28(w.cCust)).as("③ 修好后 1 条").isEqualTo(1);
    assertThat(mails(w.cCust, TemplateKey.CUST_COMMISSION_SETTLED)).isEqualTo(1);
    assertThat(noticesE28(w.aCust)).as("A 已经结过，不再发").isEqualTo(1);
  }

  // ------------------------------------------------------------------ 提佣 E-29 / E-30

  @Autowired
  app.crm.rebate.internal.CommissionWithdrawalService cwd;
  @Autowired
  app.crm.rebate.internal.CommissionWithdrawalReview cwdReview;
  @Autowired
  app.crm.approval.api.ApprovalCenter center;
  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;

  void tx(Runnable r) {
    new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(s -> r.run());
  }

  /** 外层事务里做、最后回滚 */
  void rolledBack(Runnable r) {
    new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(s -> {
      r.run();
      s.setRollbackOnly();
    });
  }

  app.crm.approval.api.Reviewer staff(String name, String... perms) {
    String email = "nitx-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1",
        email, email, name, "$2a$10$abcdefghijklmnopqrstuv", java.time.LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc = ?", Long.class, email);
    java.util.Set<String> p = new java.util.HashSet<>(java.util.Set.of(perms));
    p.add(app.crm.approval.api.Reviewer.VIEW_PERM);
    return new app.crm.approval.api.Reviewer(id, name, email, false, p, null, "127.0.0.1");
  }

  long approvalOf(app.crm.rebate.internal.CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type = 'CWD' AND ref_id = ?", Long.class, String.valueOf(r.id()));
  }

  String status(app.crm.rebate.internal.CommissionWithdrawalRepo.Row r) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, r.id());
  }

  int cwdNotices(String event, String titleZh) {
    return count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = ? AND title_zh = ?", w.cCust, event, titleZh);
  }

  /** 钱包替身不动真钱包行：通过 / 驳回前核对"余额 ≥ 冻结 ≥ 这笔"读的是真钱包行，按这张单手工摆好（钱包行能删，不是只增表） */
  void commissionWallet(String balance, String frozen) {
    jdbc.update("UPDATE wallet SET balance = ?, frozen = ? WHERE customer_id = ? AND kind = 'COMMISSION'", new BigDecimal(balance), new BigDecimal(frozen), w.cCust);
  }

  void e29Fails() {
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(spied).addNotice(eq(w.cCust), eq("E-29"), any(), any(), any(), any());
  }

  void e30Fails() {
    doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(spied).addNotice(eq(w.cCust), eq("E-30"), any(), any(), any(), any());
  }

  app.crm.rebate.internal.CommissionWithdrawalRepo.Row submit(String amount) {
    return cwd.submit(w.cCust, new BigDecimal(amount), "nitx-" + next(), "127.0.0.1");
  }

  /**
   * 提佣：提交、审批通过、审批驳回（带 E-30 还佣金钱包欠款）、IB 撤回（E-30），每条：写失败整个回滚；通过 / 驳回另有外层回滚 → 都没有；提交了 → 都在。
   * 钱包替身解冻回固定"还了欠款 3.00"（{@link Config#repaid}），让驳回 / 撤回走到 E-30
   */
  void commissionWithdrawal() {
    int cwdBefore = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust);
    // 提交：写失败整个回滚（没有提佣单、没有审批单）；提交了 → E-29 已提交 1 条
    e29Fails();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> submit("10.00")).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'", w.cCust)).isEqualTo(cwdBefore);
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'CWD' AND initiator_type = 'CUSTOMER' AND initiator_id = ?", w.cCust)).isZero();
    assertThat(cwdNotices("E-29", "提佣已提交")).isZero();
    reset(spied);
    var r1 = submit("10.00");
    assertThat(cwdNotices("E-29", "提佣已提交")).isEqualTo(1);

    // 通过：外层回滚 → 没有"已到"；写失败整个回滚（还是待审核、审批单已领取）；修好后通过 → "已到" 1 条
    commissionWallet("20.00", "10.00");
    var f1 = staff("财务 F1", "SP-07");
    tx(() -> center.claim(f1, approvalOf(r1)));
    cwdReview.review(r1.id(), day.plusDays(1));
    rolledBack(() -> {
      center.approve(f1, approvalOf(r1), null);
      assertThat(cwdNotices("E-29", "提佣已到你的钱包")).isEqualTo(1);
    });
    assertThat(status(r1)).isEqualTo("PENDING");
    assertThat(cwdNotices("E-29", "提佣已到你的钱包")).isZero();
    e29Fails();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> center.approve(f1, approvalOf(r1), null)))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(r1)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r1))).isEqualTo("CLAIMED");
    assertThat(cwdNotices("E-29", "提佣已到你的钱包")).isZero();
    reset(spied);
    tx(() -> center.approve(f1, approvalOf(r1), null));
    assertThat(status(r1)).isEqualTo("DONE");
    assertThat(cwdNotices("E-29", "提佣已到你的钱包")).isEqualTo(1);

    // 驳回（解冻时还了佣金钱包欠款 3.00 → E-30）：外层回滚 → 都没有；E-30 写失败整个回滚（还是待审核、没有驳回信和邮件）；修好后驳回 → 驳回信、邮件、E-30 各 1 条
    Config.repaid = new BigDecimal("3.00");
    var r2 = submit("5.00");
    commissionWallet("20.00", "5.00");
    tx(() -> center.claim(f1, approvalOf(r2)));
    rolledBack(() -> center.reject(f1, approvalOf(r2), "核对中"));
    assertThat(status(r2)).isEqualTo("PENDING");
    assertThat(cwdNotices("E-29", "提佣已驳回")).isZero();
    assertThat(cwdNotices("E-30", "佣金钱包欠款已归还")).isZero();
    assertThat(mails(w.cCust, TemplateKey.CUST_CWD_REJECTED)).isZero();
    e30Fails();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> center.reject(f1, approvalOf(r2), "核对中")))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(r2)).isEqualTo("PENDING");
    assertThat(cwdNotices("E-29", "提佣已驳回")).isZero();
    assertThat(mails(w.cCust, TemplateKey.CUST_CWD_REJECTED)).isZero();
    reset(spied);
    tx(() -> center.reject(f1, approvalOf(r2), "核对中"));
    assertThat(status(r2)).isEqualTo("REJECTED");
    assertThat(cwdNotices("E-29", "提佣已驳回")).isEqualTo(1);
    assertThat(mails(w.cCust, TemplateKey.CUST_CWD_REJECTED)).isEqualTo(1);
    assertThat(cwdNotices("E-30", "佣金钱包欠款已归还")).isEqualTo(1);

    // IB 撤回（解冻还了欠款 → E-30）：E-30 写失败整个回滚（还是待审核）；修好后撤回 → E-30 再 1 条
    var r3 = submit("4.00");
    e30Fails();
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> cwd.cancel(w.cCust, r3.requestId(), "127.0.0.1"))
        .isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(status(r3)).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, approvalOf(r3))).isEqualTo("PENDING");
    assertThat(cwdNotices("E-30", "佣金钱包欠款已归还")).isEqualTo(1);
    reset(spied);
    cwd.cancel(w.cCust, r3.requestId(), "127.0.0.1");
    assertThat(status(r3)).isEqualTo("WITHDRAWN");
    assertThat(cwdNotices("E-30", "佣金钱包欠款已归还")).isEqualTo(2);
    Config.repaid = BigDecimal.ZERO;
  }

  // ------------------------------------------------------------------ IB 申请通过 E-22

  @Autowired
  app.crm.ib.internal.IbApplyService ibApply;

  /** 同 IbApplyMainPathTest.Front#quotaJson：契约 E 的链路额度只插了算佣读的行，IB 申请按 content_json 读，这里补上 */
  void quotaJson(long version, List<Long> members, List<String> forex, List<String> gbp) {
    StringBuilder rates = new StringBuilder();
    for (int i = 0; i < members.size(); i++) {
      rates.append(i == 0 ? "" : ",").append("{\"group\":\"").append(w.group.replace("\\", "\\\\")).append("\",\"symbolGroup\":\"Forex\\\\Major\",\"symbol\":\"\",\"ib\":")
          .append(members.get(i)).append(",\"rate\":\"").append(forex.get(i)).append("\"}");
      rates.append(",{\"group\":\"").append(w.group.replace("\\", "\\\\")).append("\",\"symbolGroup\":\"\",\"symbol\":\"").append(w.gbp).append("\",\"ib\":")
          .append(members.get(i)).append(",\"rate\":\"").append(gbp.get(i)).append("\"}");
    }
    String ids = String.join(",", members.stream().map(String::valueOf).toList());
    jdbc.update("UPDATE chain_quota_version SET content_json = ? WHERE id = ?", "{\"members\":[" + ids + "],\"rates\":[" + rates + "]}", version);
  }

  int e22(long customer, String titleZh) {
    return count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-22' AND title_zh = ?", customer, titleZh);
  }

  /**
   * IB 申请通过（Rina 申请、上级 C）：外层回滚 → Rina、C 都没有 E-22、没有邮件、没有 IB 节点；给 Rina 的写失败、给 C 的写失败各整个回滚（还在审核中）；
   * 修好后通过 → Rina "你已成为 IB"、C "新下级"、Rina 的邮件各 1 条
   */
  void ibApplyApproved() {
    var zs = staff("销售张三", "KH-14");
    var o1 = staff("运营 O1", "SP-08");
    long rina = newCustomer();
    jdbc.update("UPDATE plan_version SET content_json = JSON_OBJECT('cells', JSON_ARRAY("
        + "JSON_OBJECT('group', ?, 'symbolGroup', 'Forex\\\\Major', 'symbol', '', 'cap', '10.00'),"
        + "JSON_OBJECT('group', ?, 'symbolGroup', '', 'symbol', ?, 'cap', '10.00'))) WHERE plan_id = ?", w.group, w.group, w.gbp, w.plan);
    quotaJson(w.chainC, List.of(w.a, w.b, w.c), List.of("1.00", "3.00", "6.00"), List.of("1.00", "2.75", "6.25"));
    // 不挂销售（sales_id 指向员工：Rina 删不掉时员工也跟着删不掉），发起人按全部数据范围
    jdbc.update("UPDATE customer SET parent_ib_id = ?, sales_id = ?, kyc_verified_at = ? WHERE id = ?", w.cCust, null,
        java.time.LocalDateTime.ofInstant(now.minus(Duration.ofDays(1)), ZoneOffset.UTC), rina);
    fixture.account(next(), rina, w.c, w.group);
    String cNo = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, w.cCust);
    var ctx = new app.crm.admin.api.AdminContext(zs.staffId(), zs.name(), zs.emailLc(), "sales", zs.perms(), "127.0.0.1", "x", false, "ALL");
    List<app.crm.ib.internal.IbApplyService.RowReq> rows = List.of(
        new app.crm.ib.internal.IbApplyService.RowReq(w.group, "Forex\\Major", "", List.of("1.00", "3.00", "4.00", "2.00")),
        new app.crm.ib.internal.IbApplyService.RowReq(w.group, "", w.gbp, List.of("1.00", "2.75", "4.25", "2.00")));
    java.util.function.Supplier<String> submit = () -> {
      String n = (String) ibApply.submit(ctx, new app.crm.ib.internal.IbApplyService.SubmitReq(rina, cNo, null, rows, "做得好", java.util.UUID.randomUUID().toString()))
          .get("no");
      now = now.plusSeconds(60);
      clock.set(now);
      return n;
    };
    java.util.function.ToLongFunction<String> approvalId = n -> jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, n);
    // #177（12-23）之前建的单 payload 里没有 parentCustomer / parentIb：测试里把新单的这两项删掉来造
    java.util.function.LongConsumer makeOld = id -> jdbc.update(
        "UPDATE approval SET payload_json = JSON_REMOVE(payload_json, '$.parentCustomer', '$.parentIb') WHERE id = ?", id);
    java.util.function.LongFunction<String> st = id -> jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, id);

    // ① 新单（payload 带 parentCustomer）：领取、通过照常走到写通知（外层回滚 → 都没有）
    String no1 = submit.get();
    long a1 = approvalId.applyAsLong(no1);
    tx(() -> center.claim(o1, a1));
    rolledBack(() -> {
      center.approve(o1, a1);
      assertThat(e22(rina, "你已成为 IB")).isEqualTo(1);
      assertThat(e22(w.cCust, "新下级")).isEqualTo(1);
    });
    assertThat(count("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", rina)).isZero();
    assertThat(e22(rina, "你已成为 IB")).isZero();
    assertThat(e22(w.cCust, "新下级")).isZero();
    assertThat(mails(rina, TemplateKey.CUST_IB_APPROVED)).isZero();
    // #347 审查 crm-review#79 🔴1：旧单照常能驳回（lockSubject 不拦）
    makeOld.accept(a1);
    tx(() -> center.reject(o1, a1, "材料不全"));
    assertThat(st.apply(a1)).isEqualTo("REJECTED");

    // ② 旧单、没领取：发起人照常能撤回
    String no2 = submit.get();
    long a2 = approvalId.applyAsLong(no2);
    makeOld.accept(a2);
    tx(() -> center.withdraw(zs, a2));
    assertThat(st.apply(a2)).isEqualTo("WITHDRAWN");

    // ③ 旧单、没领取：照常能领取；直接点通过 → 409 HANDLER_REJECTED（why = OLD_APPLY_RESAVE，后台按 why 取文案），
    // 什么都没写（审批状态、审计、站内信、IB 节点前后都不变）
    String no = submit.get();
    long aid = approvalId.applyAsLong(no);
    makeOld.accept(aid);
    tx(() -> center.claim(o1, aid));
    assertThat(st.apply(aid)).isEqualTo("CLAIMED");
    int auditsBefore = count("SELECT COUNT(*) FROM audit_log");
    int stepsBefore = count("SELECT COUNT(*) FROM approval_step WHERE approval_id = ?", aid);
    int noticesBefore = count("SELECT COUNT(*) FROM customer_notice WHERE customer_id IN (?, ?)", rina, w.cCust);
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> center.approve(o1, aid))).isInstanceOfSatisfying(app.crm.common.error.BizException.class, e -> {
      assertThat(e.code()).isEqualTo("HANDLER_REJECTED");
      assertThat(e.extra()).containsEntry("why", "OLD_APPLY_RESAVE");
    });
    assertThat(st.apply(aid)).isEqualTo("CLAIMED");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(auditsBefore);
    assertThat(count("SELECT COUNT(*) FROM approval_step WHERE approval_id = ?", aid)).isEqualTo(stepsBefore);
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id IN (?, ?)", rina, w.cCust)).isEqualTo(noticesBefore);
    assertThat(count("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", rina)).isZero();
    // 领取人在第 1 步点一次"保存"（上级没变）→ payload 补回上级节点和它的客户，之后照常能通过
    var oCtx = new app.crm.admin.api.AdminContext(o1.staffId(), o1.name(), o1.emailLc(), "ops", o1.perms(), "127.0.0.1", "x", false, "ALL");
    int rev = count("SELECT rev FROM ib_application WHERE order_no = ?", no);
    ibApply.saveDraft(oCtx, no, new app.crm.ib.internal.IbApplyService.DraftReq(cNo, null, rows, rev));
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(payload_json, '$.parentCustomer') FROM approval WHERE id = ?", Long.class, aid)).isEqualTo(w.cCust);
    assertThat(jdbc.queryForObject("SELECT JSON_EXTRACT(payload_json, '$.parentIb') FROM approval WHERE id = ?", Long.class, aid)).isEqualTo(w.c);

    for (long to : List.of(rina, w.cCust)) {
      doThrow(new DataAccessResourceFailureException("站内信写失败（测试注入）")).when(spied).addNotice(eq(to), eq("E-22"), any(), any(), any(), any());
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> center.approve(o1, aid))).as("写给 " + to + " 失败")
          .isInstanceOf(DataAccessResourceFailureException.class);
      assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("CLAIMED");
      assertThat(count("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", rina)).isZero();
      assertThat(e22(rina, "你已成为 IB")).isZero();
      assertThat(e22(w.cCust, "新下级")).isZero();
      assertThat(mails(rina, TemplateKey.CUST_IB_APPROVED)).isZero();
      reset(spied);
    }

    tx(() -> center.approve(o1, aid));
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("APPROVED");
    assertThat(e22(rina, "你已成为 IB")).isEqualTo(1);
    assertThat(e22(w.cCust, "新下级")).isEqualTo(1);
    assertThat(mails(rina, TemplateKey.CUST_IB_APPROVED)).isEqualTo(1);
  }
}
