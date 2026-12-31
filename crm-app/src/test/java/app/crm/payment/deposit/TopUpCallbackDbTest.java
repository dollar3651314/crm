package app.crm.payment.deposit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.funds.adjustment.AdjustmentService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.testsupport.PinnableClock;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.scheduling.annotation.Scheduled;

/** B3-3：TopUP 主路回调验签、金额取舍、事件号去重、同一事务入账、首次入金通知记录。 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-callback", "crm.payment.recon.enabled=true", "crm.payment.recon.scan-ms=3600000", "crm.payment.recon.scan-initial-delay-ms=3600000"})
@ActiveProfiles("test")
class TopUpCallbackDbTest {
  static final FakeTopUp TOPUP = new FakeTopUp("test-key", "test-secret");

  static {
    TOPUP.start();
  }

  /**
   * crm-fixes-c#1：服务的时钟换成平时跟着真实时间走、能按住的时钟。时间戳差 ±300 秒的边界用例按住时钟再算，
   * 用例和服务拿到同一刻（原来用例先取 Instant.now()、服务稍后再取，跨一秒时"晚 301 秒"变成差 300 被判有效，偶发红）。
   */
  @TestConfiguration
  static class PinClock {
    @Bean
    @Primary
    PinnableClock pinnableClock() {
      return new PinnableClock();
    }
  }

  @Autowired
  PinnableClock clock;

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("crm.payment.topup.url", TOPUP::baseUrl);
    r.add("crm.payment.topup.key", () -> "test-key");
    r.add("crm.payment.topup.secret", () -> "test-secret");
  }

  @Autowired
  TopUpCallbackService callback;
  @Autowired
  app.crm.customer.api.Customers customers;
  @Autowired
  DepositAddressService addresses;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  TopUpReconScan scan;
  @Autowired
  ApplicationContext ctx;
  @Autowired
  DepositExceptionService depositExceptions;
  @Autowired
  AdjustmentService adjustments;
  @Autowired
  ApprovalCenter approvals;
  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;

  @BeforeEach
  void setUp() {
    TOPUP.reset();
  }

  @AfterEach
  void tearDown() {
    clock.release();
    // 只增表不给运行账号 DELETE；用唯一客户号 / 事件号隔离断言，不清理生产表。
    // 入金开关是共用表 sys_param 里的两行：用例切过就删掉（照 AdminDepositSwitchHttpTest，SharedRowsGuard 核）
    jdbc.update("DELETE FROM sys_param WHERE param_key IN ('DEPOSIT_ENABLED','DEPOSIT_PAUSE_REASON')");
  }

  private long newCustomer(String chain) {
    String no = "KH-CB-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?,?,'CN','ACTIVE','自然流量',?,?)", no, no + "@example.test", no + "@example.test", "回调客户",
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now(), LocalDateTime.now());
    Long id = jdbc.queryForObject("SELECT id FROM customer WHERE customer_no=?", Long.class, no);
    addresses.address(id, chain);
    return id;
  }

  private String address(long customerId, String chain) {
    return jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id=? AND chain=?", String.class, customerId, chain);
  }

  private long newStaff() {
    String email = "cb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?,?,?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, "回调销售",
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
  }

  @Test
  @DisplayName("验签通过：USDT 8 位小数 HALF_UP 到分，同一事务建单并入账，FTD 和业绩事件落库")
  void validDepositCreditsAndMarksFtd() {
    long c = newCustomer("TRC20");
    // crm-a-batch#2#8（#312 审查 🟡1）：这笔首次入金是 TopUP 迟到重发的——到账在 10 分钟前，5 分钟前换了销售（A → B），回调现在才到。
    // 走真实入口 handle：业绩（入金、首次入金）要记给原销售 A，ftd_at 要等于 TopUP 到账时刻。handle 里取到的两个时刻任一接错（perfAt / at 换成 null）这里都红。
    // 用这位客户、这一笔做（不另造客户和资金单：入金写只增的业绩事件，资金单删不掉，这个类的留行上限不许调高）；分配段和两位销售用完删掉
    jdbc.update("DELETE FROM clock_sample");
    long salesA = newStaff();
    long salesB = newStaff();
    Instant now = clock.pinNow();
    Instant arrived = now.minusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    Map<String, Object> result;
    try {
      LocalDateTime t = LocalDateTime.ofInstant(now.minusSeconds(300), java.time.ZoneOffset.UTC).withNano(0);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'POOL',NULL,?,?)",
          c, salesA, t, t);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'HANDOVER',?,NULL,?)",
          c, salesB, t, t);
      FakeTopUp.Callback cb0 = TOPUP.deposit("tron", address(c, "TRC20"), "10.12345678").orElseThrow();
      FakeTopUp.Callback cb = TOPUP.arrivedAt(cb0, arrived);
      result = callback.handle(cb.body(), cb.headers());
      String txNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, (Long) result.get("fundTxId"));
      assertThat(jdbc.queryForObject("SELECT sales_id FROM perf_event WHERE event_type='DEPOSIT' AND source_id=?", Long.class, txNo))
          .as("迟到 10 分钟、中间换了销售：入金业绩按 TopUP 到账时刻 → 原销售").isEqualTo(salesA);
      assertThat(jdbc.queryForObject("SELECT sales_id FROM perf_event WHERE event_type='FIRST_DEPOSIT' AND customer_id=?", Long.class, c))
          .as("首次入金业绩也给原销售").isEqualTo(salesA);
      assertThat(jdbc.queryForObject("SELECT event_mt5_utc FROM perf_event WHERE event_type='DEPOSIT' AND source_id=?", LocalDateTime.class, txNo))
          .isEqualTo(LocalDateTime.ofInstant(arrived, java.time.ZoneOffset.UTC));
      assertThat(jdbc.queryForObject("SELECT ftd_at_utc FROM customer WHERE id=?", LocalDateTime.class, c))
          .as("ftd_at = TopUP 到账时刻").isEqualTo(LocalDateTime.ofInstant(arrived, java.time.ZoneOffset.UTC));
      assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id=?", String.class, cb.eventId())).isEqualTo("ACCEPTED");
    } finally {
      clock.release();
      jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id=?", c);
      jdbc.update("DELETE FROM staff WHERE id IN (?, ?)", salesA, salesB);
    }
    Long fundId = (Long) result.get("fundTxId");
    assertThat(result.get("accepted")).isEqualTo(true);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10.12");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id=? AND type='DEPOSIT' AND status='RECEIVED' AND provider='TOPUP'",
        Integer.class, fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT paid_amount FROM fund_tx WHERE id=?", BigDecimal.class, fundId))
        .isEqualByComparingTo("10.12");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON wl.wallet_id=w.id"
        + " WHERE w.customer_id=? AND wl.kind='CREDIT' AND wl.fund_tx_id=?", Integer.class, c, fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id=?", Long.class, c)).isEqualTo(fundId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id=? AND event_type='FIRST_DEPOSIT'", Integer.class, c))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id=? AND event_type='DEPOSIT'", Integer.class, c))
        .isEqualTo(1);
    // crm-proto-gap#1 第 2 项：E-11 客户"邮件 + 站内信"——站内信一条、邮件一封（中英两段，固定结尾），不带客户号、地址；
    // crm-usdt-wording#1（#222 审查 🟡2）/ #2（#240 审查 🟡2）：实付（TopUP 回调原始金额，假 TopUP 按 USDT 6 位小数给 10.123456）和入账 10.12 不同，
    // 站内信、邮件都写"实付 10.123456 USDT，入账 10.12 USDT"，和门户资金记录一致；邮件模板种子的单位还是"USD"（上生产前后台改成 USDT，上线检查清单 G1）
    String email = jdbc.queryForObject("SELECT email FROM customer WHERE id=?", String.class, c);
    assertThat(jdbc.queryForObject("SELECT body_zh FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", String.class, c))
        .isEqualTo("你的入金 实付 10.123456 USDT，入账 10.12 USDT 已到账。");
    assertThat(jdbc.queryForObject("SELECT body_en FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", String.class, c))
        .isEqualTo("Your deposit of 10.123456 USDT paid, 10.12 USDT has been credited.");
    Map<String, Object> mail = jdbc.queryForMap("SELECT subject, body FROM mail_outbox WHERE to_addr=? AND kind='CUST_DEPOSIT_RECEIVED'", email);
    assertThat((String) mail.get("subject")).contains("实付 10.123456 USDT，入账 10.12 USD").contains("10.123456 USDT paid, 10.12 USD");
    assertThat((String) mail.get("body")).contains("你的入金 实付 10.123456 USDT，入账 10.12 USD 已到账")
        .contains("Your deposit of 10.123456 USDT paid, 10.12 USD has been credited")
        .contains("这不是你本人的操作？请马上联系客服。").doesNotContain(address(c, "TRC20"))
        .doesNotContain(jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c));
    // crm-a-batch#2#6：迟到回调的业绩归属接着用这位客户验（入金写只增的业绩事件，客户删不掉；留行上限不许调高，不再多造客户）
    lateCallbackAttribution(c);
  }

  /** {@link #handleWithSalesChange} 看到的：两位销售、业绩记给谁、业绩时刻、按住的"现在"（取整到秒）、实际投递的回调 */
  record PerfSeen(long a, long b, Long sales, LocalDateTime eventAt, LocalDateTime nowSecond, FakeTopUp.Callback cb) {}

  /**
   * crm-a-batch#2#9（#312 复审 🟡1）：走真实入口 {@code handle} 投一笔"TopUP 到账时刻 = 现在 + arrivedOffset 秒"的入金，
   * 客户在"现在 + changeOffset 秒"从销售 A 换到 B；读这笔入金业绩记给谁、记在哪一刻。
   * 借用调用方用例本来就要入的那一笔（不另造客户和资金单，这个类的留行上限不许调高）；分配段和两位销售用完删掉。按住时钟、清掉时钟样本（偏差按 0）
   */
  private PerfSeen handleWithSalesChange(long c, FakeTopUp.Callback original, long arrivedOffset, long changeOffset) {
    jdbc.update("DELETE FROM clock_sample");
    long a = newStaff();
    long b = newStaff();
    try {
      Instant now = clock.pinNow();
      LocalDateTime t = LocalDateTime.ofInstant(now.plusSeconds(changeOffset), java.time.ZoneOffset.UTC).withNano(0);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'POOL',NULL,?,?)",
          c, a, t, t);
      jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'HANDOVER',?,NULL,?)",
          c, b, t, t);
      FakeTopUp.Callback cb = TOPUP.arrivedAt(original, now.plusSeconds(arrivedOffset).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
      Map<String, Object> result = callback.handle(cb.body(), cb.headers());
      assertThat(result.get("accepted")).isEqualTo(true);
      String txNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, (Long) result.get("fundTxId"));
      Map<String, Object> pe = jdbc.queryForMap("SELECT sales_id, event_mt5_utc FROM perf_event WHERE event_type='DEPOSIT' AND source_id=?", txNo);
      Object sales = pe.get("sales_id");
      Object at = pe.get("event_mt5_utc");
      LocalDateTime eventAt = at instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : (LocalDateTime) at;
      return new PerfSeen(a, b, sales == null ? null : ((Number) sales).longValue(), eventAt,
          LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC).withNano(0), cb);
    } finally {
      clock.release();
      jdbc.update("DELETE FROM sales_assignment_log WHERE customer_id=?", c);
      jdbc.update("DELETE FROM staff WHERE id IN (?, ?)", a, b);
    }
  }

  /**
   * crm-a-batch#2#6（#302 审查 🟡1）：换销售的时刻 T = 现在 − 2 秒。
   * 延迟 5 秒的回调（TopUP 到账 = 现在 − 5 秒，在 T 之前）没超过 60 秒门槛 → 按"现在"的 MT5 时钟记 → 新销售；
   * 延迟 10 分钟的回调（中间换了销售）超过门槛 → 按 TopUP 到账时刻记 → 原销售。
   * 入账走 {@code book}（回调入口的入账那一段），业绩时刻用回调入口同一个 {@code perfAt}；整段在事务里做完看结果、回滚——
   * 入金会写只增的钱包流水、业绩事件，资金单和客户都删不掉，留行上限（fund_tx 11 行）不许调高。按住时钟，清掉时钟样本（偏差按 0）。
   */
  private void lateCallbackAttribution(long c) {
    jdbc.update("DELETE FROM clock_sample");
    long a = newStaff();
    long b = newStaff();
    try {
      Instant now = clock.pinNow();
      Map<String, Long> who = new LinkedHashMap<>();
      new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(st -> {
        LocalDateTime t = LocalDateTime.ofInstant(now.minusSeconds(2), java.time.ZoneOffset.UTC).withNano(0);
        customers.lockForUpdate(c);
        jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'POOL',NULL,?,?)",
            c, a, t, t);
        jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at) VALUES (?,?,'HANDOVER',?,NULL,?)",
            c, b, t, t);
        TopUpCallbackService.CustomerRow row = new TopUpCallbackService.CustomerRow(c, "KH", "late@example.test", "回调客户", "ACTIVE", null, null, 1L);
        for (var e : List.of(Map.entry("late5s", now.minusSeconds(5)), Map.entry("late10m", now.minusSeconds(600)))) {
          String eventId = "evt-late-" + e.getKey() + "-" + System.nanoTime();
          long cbId = callback.insertPending(eventId, "deposit", c, "KH", "TRC20", address(c, "TRC20"), "tx-" + eventId, "{}", null);
          app.crm.funds.api.NewFundTx cmd = app.crm.funds.api.NewFundTx.of(app.crm.funds.api.FundTxType.DEPOSIT).customer(c).amount(new BigDecimal("3.00"))
              .provider("TOPUP", eventId).paid("3.00", new BigDecimal("3.00"), BigDecimal.ZERO).source("CALLBACK").to("TRC20", address(c, "TRC20"))
              .actor(app.crm.common.audit.Audit.Actor.system()).txNo("DEPLATE" + System.nanoTime());
          app.crm.funds.api.FundTx f = callback.book(row, cmd, new BigDecimal("3.00"), e.getValue(), callback.perfAt(e.getValue()), cbId, null, false);
          who.put(e.getKey(), jdbc.queryForObject("SELECT sales_id FROM perf_event WHERE event_type='DEPOSIT' AND source_id=?", Long.class, f.txNo()));
        }
        st.setRollbackOnly();
      });
      assertThat(who.get("late5s")).as("延迟 5 秒：按现在（T 之后）→ 新销售").isEqualTo(b);
      assertThat(who.get("late10m")).as("延迟 10 分钟、中间换了销售：按 TopUP 到账时刻（T 之前）→ 原销售").isEqualTo(a);
    } finally {
      clock.release();
      jdbc.update("DELETE FROM staff WHERE id IN (?, ?)", a, b);
    }
  }


  @Test
  @DisplayName("同一事件号同额重复投递：只入账一次，第二行记 DUPLICATE_SAME；B8-5（13.8 第 5 条）签名对、时间戳差 290 秒的照收，同一笔重签名再投、原样重放都只入一次")
  void duplicateSameAmountIsReplayedNotBooked() {
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "10.00").orElseThrow();
    // B8-5（13.8 第 5 条）签名对、时间戳差 290 秒的照收：第一次投递就用 290 秒前签的（本类不为它多建客户、多入一笔——入金写只增的业绩事件，删不掉，#145 残留行）
    // 按住时钟：服务验时间戳时和这里同一刻（crm-fixes-c#1）
    FakeTopUp.Callback at290 = TOPUP.signedAt(cb, clock.pinNow().getEpochSecond() - 290);
    Map<String, Object> first = callback.handle(at290.body(), at290.headers());
    clock.release();
    assertThat(first.get("accepted")).as("签名对、差 290 秒照收").isEqualTo(true);
    FakeTopUp.Callback again = TOPUP.redeliver(cb);

    Map<String, Object> second = callback.handle(again.body(), again.headers());
    assertThat(second.get("duplicate")).isEqualTo(true);
    assertThat(second.get("result")).isEqualTo("DUPLICATE_SAME");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='DUPLICATE_SAME'",
        Integer.class, cb.eventId())).isEqualTo(1);
    // #194：第一次入账那行是占位行改成的已接受（指向入金单），没有留下 PENDING
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='ACCEPTED' AND fund_tx_id IS NOT NULL",
        Integer.class, cb.eventId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='PENDING'", Integer.class, cb.eventId()))
        .isZero();
    assertThat(first).isNotNull();

    // B8-5：同一笔重签名再投、原样重放（290 秒那次）都只入一次
    FakeTopUp.Callback resigned = TOPUP.resign(cb);
    callback.handle(resigned.body(), resigned.headers());
    callback.handle(at290.body(), at290.headers());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).as("重放只入一次").isEqualTo(1);
    // crm-proto-gap#1 E-11 邮件：重复投递、重签名、重放都只发一封（邮件跟着入账走，去重分支不发）
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr=(SELECT email FROM customer WHERE id=?) AND kind='CUST_DEPOSIT_RECEIVED'",
        Integer.class, c)).as("重复投递只发一封入金邮件").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c)).isEqualByComparingTo("10.00");
  }

  @Test
  @DisplayName("同一事件号不同金额：不重复入账，记 DIFFERENT_AMOUNT 待财务")
  void sameEventDifferentAmountGoesToFinance() {
    long c = newCustomer("TRC20");
    // crm-a-batch#2#9（#312 复审 🟡1）：入口接线的另一个方向——TopUP 时刻在将来 10 分钟（TopUP 时钟快），2 分钟前换了销售：
    // 业绩按现在记（时刻 = 现在、不在将来）→ 新销售。handle 里一律按 TopUP 时刻记（perfAt = at）时这里红
    PerfSeen seen = handleWithSalesChange(c, TOPUP.deposit("tron", address(c, "TRC20"), "10.00").orElseThrow(), 600, -120);
    assertThat(seen.sales()).as("TopUP 时刻在将来：按现在 → 新销售").isEqualTo(seen.b());
    assertThat(seen.eventAt()).as("业绩时刻是现在，不在将来").isEqualTo(seen.nowSecond());
    FakeTopUp.Callback cb = seen.cb();
    FakeTopUp.Callback other = TOPUP.sameEventOtherAmount(cb, "11.00");

    Map<String, Object> result = callback.handle(other.body(), other.headers());
    assertThat(result.get("result")).isEqualTo("DIFFERENT_AMOUNT");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='DIFFERENT_AMOUNT'",
        Integer.class, cb.eventId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT finance_status FROM provider_callback WHERE event_id=? AND handle_result='DIFFERENT_AMOUNT'",
        String.class, cb.eventId())).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("AC-04-05 签名坏或时间戳过期：401、不入账、回调留 INVALID 记录（超管告警待补）")
  void badSignatureDoesNotCredit() {
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "10.00").orElseThrow();
    FakeTopUp.Callback bad = TOPUP.badSignature(cb);
    assertThatThrownBy(() -> callback.handle(bad.body(), bad.headers()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(401);
          assertThat(e.code()).isEqualTo("TOPUP_SIGNATURE");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND verify_result='INVALID'",
        Integer.class, cb.eventId())).isEqualTo(1);

    // B8-5（13.8 第 5 条）：时间戳差 300 秒以上（早 301 秒、晚 301 秒）→ 401、不入账（同一位客户另一笔，不多建客户）
    FakeTopUp.Callback cb2 = TOPUP.deposit("tron", address(c, "TRC20"), "10.00").orElseThrow();
    // 按住时钟（crm-fixes-c#1）：原来这里取 Instant.now()、服务验签时再取一次，中间跨一秒"晚 301 秒"就成了差 300 秒、被判有效（偶发红）。
    // 按住后两边同一刻：差 301 一定拒；差 290 照收见上面 duplicateSameAmountIsReplayedNotBooked（同样按住）
    long now = clock.pinNow().getEpochSecond();
    for (long at : new long[] {now - 301, now + 301}) {
      FakeTopUp.Callback old = TOPUP.signedAt(cb2, at);
      assertThatThrownBy(() -> callback.handle(old.body(), old.headers()))
          .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("TOPUP_SIGNATURE"));
    }
    clock.release();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb2.eventId())).isZero();
  }

  @Test
  @DisplayName("未知类型：返回接受并记 UNKNOWN_TYPE，不建资金单")
  void unknownTypeIsIgnored() {
    FakeTopUp.Callback cb = TOPUP.emit("withdrawal.updated", Map.of("withdrawal_no", "WD-X", "kind", "payout"));
    Map<String, String> headers = new LinkedHashMap<>(cb.headers());
    headers.put("X-TopUP-Key", "test-key");
    Map<String, Object> result = callback.handle(cb.body(), headers);
    assertThat(result.get("accepted")).isEqualTo(true);
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id=?", String.class, cb.eventId()))
        .isEqualTo("UNKNOWN_TYPE");
  }

  @Test
  @DisplayName("B4-1 出金回调找不到付款编号：返回接受并记 UNKNOWN_WITHDRAWAL，不建资金单")
  void unknownWithdrawalIsRecorded() {
    FakeTopUp.Callback cb = TOPUP.emit("withdrawal.updated",
        Map.of("withdrawal_no", "WD-NOT-FOUND", "kind", "payout", "status", "completed"));
    Map<String, String> headers = new LinkedHashMap<>(cb.headers());
    headers.put("X-TopUP-Key", "test-key");
    Map<String, Object> result = callback.handle(cb.body(), headers);
    assertThat(result.get("accepted")).isEqualTo(true);
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id=?", String.class, cb.eventId()))
        .isEqualTo("UNKNOWN_WITHDRAWAL");
  }

  @Test
  @DisplayName("同一合法事件号 8 线程 × 5 轮真并发：只有一张入账单、钱包只加一次")
  void concurrentCallbackOnlyBooksOnce() throws Exception {
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "10.00").orElseThrow();
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      for (int round = 1; round <= 5; round++) {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          fs.add(pool.submit(() -> {
            start.await();
            return callback.handle(cb.body(), cb.headers());
          }));
        }
        start.countDown();
        List<Map<String, Object>> results = new ArrayList<>();
        for (Future<Map<String, Object>> f : fs) results.add(f.get(60, TimeUnit.SECONDS));
        assertThat(results).hasSize(8);
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isEqualTo(1);
    Long fundId = jdbc.queryForObject("SELECT id FROM fund_tx WHERE provider_event_id=?", Long.class, cb.eventId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON wl.wallet_id=w.id"
        + " WHERE w.customer_id=? AND wl.kind='CREDIT' AND wl.fund_tx_id=?", Integer.class, c, fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("10.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=?", Integer.class, cb.eventId()))
        .isEqualTo(40);
    // #194 审查 🔴1：入账事务先插占位行（PENDING）再读；撞 fund_tx 事件号唯一键的那些整个回滚、另记一行。提交出去的行里没有占位行，
    // 1 行已接受，其余 39 行都是重复（和改前一样）
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='PENDING'", Integer.class, cb.eventId()))
        .isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='ACCEPTED' AND fund_tx_id=?", Integer.class,
        cb.eventId(), fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='DUPLICATE_SAME' AND fund_tx_id=?", Integer.class,
        cb.eventId(), fundId)).isEqualTo(39);
  }

  @Test
  @DisplayName("AC-04-03 AC-04-51 主流程：开关关着 TopUP 回调照常入账（验签→入金单→钱包），同一笔重复只入一次，FTD 和销售 / IB 通知落库")
  void switchOffCallbackStillCreditsOnce() {
    long ib = newCustomer("TRC20");
    long sales = newStaff();
    long c = newCustomer("TRC20");
    jdbc.update("UPDATE customer SET sales_id=?, parent_ib_id=? WHERE id=?", sales, ib, c);
    String addr = address(c, "TRC20");

    // 后台把入金开关关掉（门户这边地址隐藏、写原因）；回调不受影响
    addresses.setEnabled(sales, "B3-3 测试运营", "127.0.0.1", false, "TopUP 维护中");
    try {
    assertThat(addresses.enabled()).isFalse();
    assertThat(addresses.address(c, "TRC20")).isNull();

    Map<String, Object> data = new LinkedHashMap<>();
    data.put("customer_id", jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c));
    data.put("chain", "tron");
    data.put("address", addr);
    data.put("txid", "b3e3-tx-1");
    data.put("amount", "100.123456");
    data.put("fee", "1.00");
    data.put("credited", "100.123456");
    data.put("time", Instant.now().toString());
    FakeTopUp.Callback cb = TOPUP.emit("deposit", data);

    Map<String, Object> result = callback.handle(cb.body(), cb.headers());
    long fundId = ((Number) result.get("fundTxId")).longValue();
    assertThat(result.get("accepted")).isEqualTo(true);

    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("100.12");
    Map<String, Object> fund = jdbc.queryForMap("SELECT type, status, provider, provider_event_id, paid_raw, paid_amount, provider_fee,"
        + " source, to_chain, to_address FROM fund_tx WHERE id=?", fundId);
    assertThat(fund.get("type")).isEqualTo("DEPOSIT");
    assertThat(fund.get("status")).isEqualTo("RECEIVED");
    assertThat(fund.get("provider")).isEqualTo("TOPUP");
    assertThat(fund.get("provider_event_id")).isEqualTo(cb.eventId());
    assertThat(fund.get("paid_raw")).isEqualTo("100.123456");
    assertThat((BigDecimal) fund.get("paid_amount")).isEqualByComparingTo("100.12");
    assertThat((BigDecimal) fund.get("provider_fee")).isEqualByComparingTo("1.00");
    assertThat(fund.get("source")).isEqualTo("CALLBACK");
    assertThat(fund.get("to_chain")).isEqualTo("TRC20");
    assertThat(fund.get("to_address")).isEqualTo(addr);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON wl.wallet_id=w.id"
        + " WHERE w.customer_id=? AND wl.kind='CREDIT' AND wl.fund_tx_id=?", Integer.class, c, fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id=?", Long.class, c)).isEqualTo(fundId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE customer_id=? AND event_type='FIRST_DEPOSIT'", Integer.class, c))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", Integer.class, c))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id=? AND object_id=?",
        Integer.class, sales, String.valueOf(fundId))).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", Integer.class, ib))
        .isEqualTo(1);
    // 给上级 IB 的门户站内信：说明书 36 的 MG-6（只给打码名、只说"已入金"，不显示入金金额）、C162（不带客户号）
    String cNo = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c);
    Map<String, Object> ibNotice = jdbc.queryForMap(
        "SELECT title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", ib);
    assertThat((String) ibNotice.get("body_zh")).isEqualTo("名下客户 回** 已完成首次入金。");
    assertThat((String) ibNotice.get("body_en")).isEqualTo("Your referral 回** has made a first deposit.");
    for (Object v : ibNotice.values()) {
      assertThat((String) v).as("IB 信不带客户号、金额、客户全名")
          .doesNotContain(cNo).doesNotContain(cNo.substring(cNo.length() - 6)).doesNotContain("100.12").doesNotContain("100.123456")
          .doesNotContain("99.12").doesNotContain("USDT").doesNotContain("回调客户");
    }
    // 销售该看到的仍看到（说明书 36 MG-8：员工站内信给完整客户号；E-11 写实付金额、入金单号；#141 审查 🟡1）
    Map<String, Object> salesNotice = jdbc.queryForMap(
        "SELECT event_code, params_json FROM staff_notice WHERE recipient_staff_id=? AND object_id=?", sales, String.valueOf(fundId));
    assertThat(salesNotice.get("event_code")).isEqualTo("E-11");
    String fundTxNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, fundId);
    assertThat(String.valueOf(salesNotice.get("params_json"))).contains("\"customerNo\": \"" + cNo + "\"").contains("\"amount\": \"100.12\"")
        .contains("\"fundTxNo\": \"" + fundTxNo + "\"");
    // 客户自己那条照常写实付金额（E-11"写实付金额"）
    assertThat(jdbc.queryForObject("SELECT body_zh FROM customer_notice WHERE customer_id=? AND event='E-11_FTD'", String.class, c))
        .contains("100.12");
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id=?", String.class, cb.eventId()))
        .isEqualTo("ACCEPTED");

    // 同一笔回调重复来：只入一次，钱包、流水、入金单都不变，重复记一行 DUPLICATE_SAME
    FakeTopUp.Callback again = TOPUP.redeliver(cb);
    Map<String, Object> second = callback.handle(again.body(), again.headers());
    assertThat(second.get("duplicate")).isEqualTo(true);
    assertThat(second.get("result")).isEqualTo("DUPLICATE_SAME");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .isEqualByComparingTo("100.12");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON wl.wallet_id=w.id"
        + " WHERE w.customer_id=? AND wl.kind='CREDIT' AND wl.fund_tx_id=?", Integer.class, c, fundId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE event_id=? AND handle_result='DUPLICATE_SAME'",
        Integer.class, cb.eventId())).isEqualTo(1);

    // 回调不会把开关打开
    assertThat(addresses.enabled()).isFalse();
    } finally {
      addresses.setEnabled(sales, "B3-3 测试运营", "127.0.0.1", true, "测试结束恢复");
    }
  }

  @Test
  @DisplayName("AC-04-13 冲正：单子标已冲正、差异 1 行、负的 DEPOSIT_REVERSED + FIRST_DEPOSIT_REVERSED、FTD 清空、客户站内信，钱包余额不变")
  void reversedDepositFullFlow() {
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "100.00").orElseThrow();
    callback.handle(cb.body(), cb.headers());
    long fundId = jdbc.queryForObject("SELECT id FROM fund_tx WHERE provider_event_id=?", Long.class, cb.eventId());
    String txNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, fundId);
    long depositId = TOPUP.deposits.get(0).id();
    assertThat(cb.eventId()).as("到账事件号是 evt_…，不是到账编号").startsWith("evt_").isNotEqualTo(String.valueOf(depositId));
    BigDecimal walletBefore = jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c);
    assertThat(walletBefore).as("入金后钱包余额").isEqualByComparingTo("100.00");
    int ledgerBefore = jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON w.id=wl.wallet_id WHERE w.customer_id=?",
        Integer.class, c);
    FakeTopUp.Callback rev = TOPUP.reverseDeposit(TOPUP.deposits.get(0), "chain_reorg");
    Map<String, Object> out = callback.handle(rev.body(), rev.headers());
    assertThat(out.get("reversed")).isEqualTo(true);

    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id=?", Boolean.class, fundId)).isTrue();
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, fundId)).isEqualTo("RECEIVED");
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .as("冲正不扣钱").isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON w.id=wl.wallet_id WHERE w.customer_id=?",
        Integer.class, c)).as("冲正不写流水").isEqualTo(ledgerBefore);
    Map<String, Object> diff = jdbc.queryForMap("SELECT party, diff_type, ref_no, crm_amount FROM recon_diff WHERE ref_no=?", txNo);
    assertThat(diff.get("party")).isEqualTo("TOPUP");
    assertThat(diff.get("diff_type")).isEqualTo("TOPUP_REVERSED");
    assertThat((BigDecimal) diff.get("crm_amount")).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT amount FROM perf_event WHERE event_type='DEPOSIT_REVERSED' AND source_id=?", BigDecimal.class, txNo))
        .isEqualByComparingTo("-100.00");
    assertThat(jdbc.queryForObject("SELECT amount FROM perf_event WHERE event_type='FIRST_DEPOSIT_REVERSED' AND source_id=?", BigDecimal.class, txNo))
        .isEqualByComparingTo("-100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE event_type='FIRST_DEPOSIT_REVERSED' AND source_id=?", Integer.class, txNo))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id=?", Long.class, c)).isNull();
    String body = jdbc.queryForObject("SELECT body_zh FROM customer_notice WHERE customer_id=? AND event='E-41'", String.class, c);
    assertThat(body).contains("100.00").doesNotContain(txNo);

    FakeTopUp.Callback again = TOPUP.redeliver(rev);
    Map<String, Object> dup = callback.handle(again.body(), again.headers());
    assertThat(dup.get("reversed")).isEqualTo(false);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no=?", Integer.class, txNo)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM perf_event WHERE source_id=? AND event_type LIKE '%REVERSED'", Integer.class, txNo))
        .isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=? AND event='E-41'", Integer.class, c)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c))
        .as("重复冲正后余额仍不变").isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id=?", Long.class, c)).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON w.id=wl.wallet_id WHERE w.customer_id=?",
        Integer.class, c)).as("重复冲正后流水仍不变").isEqualTo(ledgerBefore);
  }

  @Test
  @DisplayName("补漏扫描：TopUP 有、crm 没有 → 只记一条 TOPUP_MISSING（服务器日用到账时刻）；连跑两轮行数不变，不入账、不动钱包")
  void reconScanRecordsMissingOnce() {
    long bookedCustomer = newCustomer("TRC20");
    FakeTopUp.Callback booked = TOPUP.deposit("tron", address(bookedCustomer, "TRC20"), "10.00").orElseThrow();
    callback.handle(booked.body(), booked.headers());
    BigDecimal walletBefore = jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, bookedCustomer);
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "88.00").orElseThrow();
    FakeTopUp.Deposit missing = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    String refNo = String.valueOf(missing.id());
    assertThat(cb.eventId()).as("到账事件号是 evt_…，不是到账编号").startsWith("evt_").isNotEqualTo(refNo);
    scan.run();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type='TOPUP_MISSING'", Integer.class,
        bookedCustomer)).as("已入账的到账不能被扫描成缺失").isZero();
    Map<String, Object> diff = jdbc.queryForMap("SELECT server_day, diff_type, ref_no, customer_id, fund_tx_id, party_amount FROM recon_diff WHERE ref_no=?",
        refNo);
    assertThat(diff.get("diff_type")).isEqualTo("TOPUP_MISSING");
    assertThat(((Number) diff.get("customer_id")).longValue()).isEqualTo(c);
    assertThat(diff.get("fund_tx_id")).isNull();
    assertThat((BigDecimal) diff.get("party_amount")).isEqualByComparingTo("88.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id=?", Integer.class, cb.eventId())).isZero();
    scan.run();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE ref_no=?", Integer.class, refNo)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT seen_count FROM recon_diff WHERE ref_no=?", Integer.class, refNo)).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger wl JOIN wallet w ON w.id=wl.wallet_id WHERE w.customer_id=?", Integer.class, c))
        .as("扫描不加钱、不写流水").isZero();
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, bookedCustomer))
        .as("扫描不动已有钱包").isEqualByComparingTo(walletBefore);
  }

  @Test
  @DisplayName("到账事件号 evt_… 与到账编号不同：冲正按（链、交易哈希）找原单，已入账的到账不被扫描成缺失")
  void eventIdDiffersFromDepositId() {
    long c = newCustomer("TRC20");
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c, "TRC20"), "12.00").orElseThrow();
    FakeTopUp.Deposit d = TOPUP.deposits.get(0);
    assertThat(cb.eventId()).as("到账事件号是 evt_…").startsWith("evt_");
    assertThat(cb.eventId()).as("事件号和到账编号不同").isNotEqualTo(String.valueOf(d.id()));
    // crm-a-batch#2#9（#312 复审 🟡1）：门槛内的迟到（TopUP 到账 5 秒前，2 秒前换了销售）按现在记 → 新销售；
    // handle 里一律按 TopUP 时刻记（perfAt = at）时会记给原销售，这里红。事件号不变，后面的冲正、扫描照旧
    PerfSeen seen = handleWithSalesChange(c, cb, -5, -2);
    assertThat(seen.sales()).as("迟到 5 秒（门槛内）：按现在 → 新销售").isEqualTo(seen.b());
    assertThat(seen.eventAt()).as("业绩时刻是现在").isEqualTo(seen.nowSecond());
    scan.run();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE customer_id=? AND diff_type='TOPUP_MISSING'", Integer.class, c))
        .as("已入账的到账按链 + 交易哈希对上，不记缺失").isZero();
    FakeTopUp.Callback rev = TOPUP.reverseDeposit(d, "reorg");
    assertThat(rev.body()).contains("\"deposit_id\":\"" + d.id() + "\"");
    assertThat(callback.handle(rev.body(), rev.headers()).get("reversed")).isEqualTo(true);
    long fundId = jdbc.queryForObject("SELECT id FROM fund_tx WHERE provider_event_id=?", Long.class, cb.eventId());
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id=?", Boolean.class, fundId)).isTrue();
  }

  @Test
  @DisplayName("补漏扫描跨日：D 日到账、D+1 日扫描，server_day 是 D")
  void reconScanUsesDepositServerDay() {
    long c = newCustomer("TRC20");
    String customerNo = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, c);
    LocalDate d = ServerTime.serverDay(Instant.now()).minusDays(1);
    Instant at = ServerTime.dayStartUtc(d).plusSeconds(3600);
    long id = 8_000_000_000L + (System.nanoTime() % 1_000_000_000L);
    String txid = "0x-cross-day-" + id;
    TOPUP.deposits.add(new FakeTopUp.Deposit(id, customerNo, "tron", address(c, "TRC20"), txid, new BigDecimal("5.00"), BigDecimal.ZERO, at));
    scan.run();
    Map<String, Object> diff = jdbc.queryForMap(
        "SELECT DATE_FORMAT(server_day,'%Y-%m-%d') AS day, diff_type, party_amount FROM recon_diff WHERE ref_no=?", String.valueOf(id));
    assertThat(diff.get("diff_type")).isEqualTo("TOPUP_MISSING");
    assertThat(diff.get("day")).isEqualTo(d.toString());
    assertThat((BigDecimal) diff.get("party_amount")).isEqualByComparingTo("5.00");
  }

  @Test
  @DisplayName("补漏扫描登记进调度器：默认 6 小时一轮、启动后 60 秒内第一轮")
  void reconScanIsScheduled() throws Exception {
    Scheduled s = TopUpReconScan.class.getMethod("run").getAnnotation(Scheduled.class);
    assertThat(s.fixedDelayString()).isEqualTo("${crm.payment.recon.scan-ms:21600000}");
    assertThat(s.initialDelayString()).isEqualTo("${crm.payment.recon.scan-initial-delay-ms:60000}");
    boolean registered = ctx.getBeansOfType(org.springframework.scheduling.config.ScheduledTaskHolder.class).values().stream()
        .flatMap(h -> h.getScheduledTasks().stream())
        .anyMatch(t -> t.getTask().getRunnable().toString().contains("TopUpReconScan"));
    assertThat(registered).as("容器里登记了 TopUpReconScan#run").isTrue();
  }


  @Test
  @DisplayName("AC-04-07 同号不同额进财务待办：a) 核实 100 标不入账钱包仍 100；b) 核实 120 发起 +20 补差，通过后钱包 120")
  void ac0407FinanceHandlesDifferentAmount() {
    // a) 核实 100：标不入账
    long c1 = newCustomer("TRC20");
    FakeTopUp.Callback cb1 = TOPUP.deposit("tron", address(c1, "TRC20"), "100.00").orElseThrow();
    callback.handle(cb1.body(), cb1.headers());
    FakeTopUp.Callback other1 = TOPUP.sameEventOtherAmount(cb1, "120.00");
    callback.handle(other1.body(), other1.headers());
    long cbId1 = jdbc.queryForObject("SELECT id FROM provider_callback WHERE event_id=? AND handle_result='DIFFERENT_AMOUNT'",
        Long.class, cb1.eventId());
    AdminContext fin = new AdminContext(newStaff(), "财务 F1", "fin-b43@example.test", "fin", Set.of("ZJ-03", "ZJ-07", "ZJ-08"),
        "127.0.0.1", "x", false, "ALL");
    depositExceptions.claim(fin, cbId1);
    depositExceptions.notCredit(fin, cbId1, "TopUP 核实原 100.00");
    assertThat(jdbc.queryForObject("SELECT finance_status FROM provider_callback WHERE id=?", String.class, cbId1)).isEqualTo("NOT_CREDITED");
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c1))
        .isEqualByComparingTo("100.00");

    // b) 核实 120：从这条记录发起 +20 补差，通过后钱包 120
    long c2 = newCustomer("TRC20");
    FakeTopUp.Callback cb2 = TOPUP.deposit("tron", address(c2, "TRC20"), "100.00").orElseThrow();
    callback.handle(cb2.body(), cb2.headers());
    FakeTopUp.Callback other2 = TOPUP.sameEventOtherAmount(cb2, "120.00");
    callback.handle(other2.body(), other2.headers());
    long cbId2 = jdbc.queryForObject("SELECT id FROM provider_callback WHERE event_id=? AND handle_result='DIFFERENT_AMOUNT'",
        Long.class, cb2.eventId());
    depositExceptions.claim(fin, cbId2);
    long fundId = depositExceptions.createAdjustment(fin, cbId2, "TopUP 核实 120.00");
    assertThat(jdbc.queryForObject("SELECT amount FROM fund_tx WHERE id=?", BigDecimal.class, fundId)).isEqualByComparingTo("20.00");
    assertThat(jdbc.queryForObject("SELECT finance_status FROM provider_callback WHERE id=?", String.class, cbId2)).isEqualTo("ADJUSTED");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(fundId));
    Reviewer f2 = reviewer("财务 F2");
    new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(s -> {
      approvals.claim(f2, aid);
      approvals.approve(f2, aid);
    });
    assertThat(jdbc.queryForObject("SELECT balance FROM wallet WHERE customer_id=? AND kind='MAIN'", BigDecimal.class, c2))
        .isEqualByComparingTo("120.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=?", Integer.class, c2)).isEqualTo(2);
  }

  private Reviewer reviewer(String name) {
    String email = "b43-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, "127.0.0.1");
  }
}
