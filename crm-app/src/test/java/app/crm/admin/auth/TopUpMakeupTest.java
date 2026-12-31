package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-4 TopUP 入金对账 + 补单入账（任务书 -3 B6-4；说明书 R-04-11、R-13-03、13.7；W④-1）：
 * 回调没发 → 次日对账记"TopUP 有、crm 没有" → 财务领取、补单入账 → 钱包只入一次；迟到的回调记"已去重"指向补单那张单（AC-04-52）；
 * 补单和迟到回调同时到、同一差异两次补单（闸门 + data_lock_waits）；实付 100.123456 对 100.12 算一致（AC-13-57）；某个客户查失败只少覆盖一个（AC-13-03）。
 * 假 TopUP 的钟跟着测试时钟走（回调验签比时间戳）。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-topup-makeup")
@org.springframework.context.annotation.Import(TopUpMakeupTest.HookConfig.class)
// #145 收尾（主会话 12-24 授权改别人用例，只改收尾不改断言）：类结束把本类造的、能删的客户 / 员工 / 资金单删掉，只增表挡住的留下进名单
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class TopUpMakeupTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/recon/diffs";
  static final String GATE_CUSTOMER = "SELECT id FROM customer WHERE id = ? FOR UPDATE";
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("mk-key", "mk-secret", new Clock() {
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
    r.add("crm.payment.topup.key", () -> "mk-key");
    r.add("crm.payment.topup.secret", () -> "mk-secret");
  }

  @Autowired ReconOps recon;
  /** spy：两位客户补单同时做的闸门挂在插占位回调记录之前（{@link #raceBeforePlaceholder}） */
  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean TopUpCallbackService callback;
  @Autowired DepositAddressService addresses;
  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired app.crm.funds.api.WithdrawalPayoutOps withdrawals;
  @Autowired app.crm.funds.api.WithdrawalSuspendOps suspends;
  @Autowired app.crm.recon.internal.ReconDiffService diffService;

  @BeforeEach
  void setUpTopUp() {
    now = clock;
    TOPUP.reset();
    app.crm.payment.deposit.InsertPendingHook.install(callback, c -> {
      if (placeholderGated.remove(c)) jdbc.queryForList(GATE_ADDRESS, Long.class, c);
    });
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    now = Clock.systemUTC();
  }

  // ---------------------------------------------------------------- 造数据

  long customer() {
    String email = "b64-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id); // 已认证（认证通过后才能取入金地址）
    addresses.address(id, "TRC20");
    wallets.createBoth(id);
    return id;
  }

  String no(long c) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
  }

  String address(long c) {
    return jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, c);
  }

  /** TopUP 到了一笔，回调丢了（没投递）；返回丢掉的回调和到账编号 */
  record Lost(FakeTopUp.Callback cb, String depositId) {}

  Lost lostDeposit(long c, String amount) {
    TOPUP.dropNextCallbacks.set(1);
    TOPUP.deposit("tron", address(c), amount);
    assertThat(TOPUP.lost).as("回调没发").hasSize(1);
    FakeTopUp.Callback cb = TOPUP.lost.remove(0);
    FakeTopUp.Deposit d = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    return new Lost(cb, String.valueOf(d.id()));
  }

  BigDecimal balance(long c) {
    return wallet.read(c, Wallets.MAIN).balance();
  }

  long deposits(long c) {
    return count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'DEPOSIT'", c);
  }

  Long diffId(String type, String ref) {
    List<Long> ids = jdbc.queryForList("SELECT id FROM recon_diff WHERE party = 'TOPUP' AND diff_type = ? AND ref_no = ?", Long.class, type, ref);
    return ids.isEmpty() ? null : ids.get(0);
  }

  long todoCount(Who w) throws Exception {
    for (JsonNode n : getOk("/api/admin/home/todos", w).get("items")) {
      if ("RECON_DIFF".equals(n.get("source").asString())) return Long.parseLong(n.get("titleZh").asString().split(" ")[0]);
    }
    return 0;
  }

  /** 次日对账：时钟拨到第二天，跑 D 日的 TopUP 入金对账 */
  ReconOps.Batch nextDayRecon(LocalDate day) {
    clock.set(day.plusDays(1).atTime(3, 0).toInstant(ZoneOffset.UTC));
    return recon.runTopUpDeposits(day);
  }

  // ---------------------------------------------------------------- 主路径

  @Test
  @DisplayName("AC-04-01 AC-04-52（W④-1）：Budi 钱包 0，TopUP 实付 100.00 回调没发 → 次日对账差异 1 条（TopUP 有、crm 没有）、财务待办 +1 → 领取、补单入账 → "
      + "钱包 100.00、单子已到账（补单、24 小时不能出金）、差异已处理、客户收到入账通知；再补一次被挡；原来那笔回调迟到 → 一条\"已去重\"指向补单那张单，钱包仍 100.00、不再通知")
  void AC_04_01_回调没发次日对账补单() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer();
    assertThat(balance(c)).isEqualByComparingTo("0.00");
    Lost lost = lostDeposit(c, "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    Instant arrivedAt = clock.instant();
    long todo0 = todoCount(f1);

    // 次日对账
    ReconOps.Batch b = nextDayRecon(day);
    f1 = relogin(f1);
    assertThat(b.party()).isEqualTo("TOPUP");
    assertThat(b.coverageTotal()).as("覆盖 = 有入金地址的客户都查成功").isEqualTo(b.covered()).isPositive();
    Long d = diffId("TOPUP_MISSING", lost.depositId());
    assertThat(d).as("对账差异 1 条：TopUP 有、crm 没有，关联号 = TopUP 到账编号").isNotNull();
    Map<String, Object> row = jdbc.queryForMap("SELECT server_day, customer_id, party_amount, party_amount_raw, status FROM recon_diff WHERE id = ?", d);
    assertThat(row.get("server_day").toString()).isEqualTo(day.toString());
    assertThat(((Number) row.get("customer_id")).longValue()).isEqualTo(c);
    assertThat((BigDecimal) row.get("party_amount")).isEqualByComparingTo("100.00");
    assertThat(row.get("status")).isEqualTo("OPEN");
    assertThat(todoCount(f1)).as("财务待办 +1").isEqualTo(todo0 + 1);
    assertThat(balance(c)).as("对账只记差异、不入账").isEqualByComparingTo("0.00");
    assertThat(count("SELECT recon_batch.coverage_done FROM recon_batch WHERE server_day = ? AND party = 'TOPUP'", day)).isEqualTo(b.covered());

    // 领取 → 补单入账
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    JsonNode listed = getOk(BASE + "?q=" + lost.depositId(), f1).get("items").get(0);
    assertThat(listed.get("actions").toString()).contains("makeup");
    JsonNode res = body(post(BASE + "/" + d + "/makeup", f1).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE")));
    long fund = res.get("fundTxId").asLong();

    assertThat(balance(c)).as("钱包 100.00").isEqualByComparingTo("100.00");
    Map<String, Object> f = jdbc.queryForMap("SELECT type, status, makeup, paid_amount, source, provider_event_id FROM fund_tx WHERE id = ?", fund);
    assertThat(f.get("type")).isEqualTo("DEPOSIT");
    assertThat(f.get("status")).as("单子已到账").isEqualTo("RECEIVED");
    assertThat(((Number) f.get("makeup")).intValue()).as("补单入账：24 小时内不能出金（N12 ②）").isEqualTo(1);
    assertThat((BigDecimal) f.get("paid_amount")).isEqualByComparingTo("100.00");
    assertThat(f.get("provider_event_id")).isEqualTo("makeup:" + lost.depositId());
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE w.customer_id = ? AND l.kind = 'CREDIT' AND l.fund_tx_id = ?", c, fund))
        .isEqualTo(1);
    Map<String, Object> done = jdbc.queryForMap("SELECT status, handle_method, handle_fund_tx_id, handled_by FROM recon_diff WHERE id = ?", d);
    assertThat(done.get("status")).as("差异已处理").isEqualTo("DONE");
    assertThat(done.get("handle_method")).isEqualTo("MAKEUP");
    assertThat(((Number) done.get("handle_fund_tx_id")).longValue()).isEqualTo(fund);
    assertThat(((Number) done.get("handled_by")).longValue()).isEqualTo(f1.id());
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event LIKE 'E-11%'", c)).as("客户收到入账通知").isEqualTo(1);
    assertThat(depositMails(c)).as("crm-proto-gap#1 第 2 项：补单入账也发 E-11 入账邮件，一封").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT event_mt5_utc FROM perf_event WHERE customer_id = ? AND event_type = 'DEPOSIT'", LocalDateTime.class, c))
        .as("业绩入金事件按 TopUP 到账时刻（7.7）").isEqualTo(LocalDateTime.ofInstant(arrivedAt, ZoneOffset.UTC));
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id = ?", Long.class, c)).as("首次入金").isEqualTo(fund);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ? AND action = '补单入账'", String.valueOf(d))).isEqualTo(1);
    assertThat(todoCount(f1)).as("差异已处理，待办回到原来").isEqualTo(todo0);

    // 再补一次被挡：不入账、不记审计
    long audit0 = diffAudits(d);
    post(BASE + "/" + d + "/makeup", f1).andExpect(status().isConflict());
    assertThat(diffAudits(d)).as("被挡的补单不记审计").isEqualTo(audit0);
    assertThat(deposits(c)).isEqualTo(1);
    assertThat(balance(c)).isEqualByComparingTo("100.00");

    // AC-04-52：原来那笔回调迟到（TopUP 重试：同一事件号、新时间戳和签名）
    FakeTopUp.Callback late = TOPUP.redeliver(lost.cb());
    Map<String, Object> r = callback.handle(late.body(), late.headers());
    assertThat(r.get("duplicate")).isEqualTo(true);
    Map<String, Object> cbRow = jdbc.queryForMap("SELECT handle_result, fund_tx_id, message FROM provider_callback WHERE event_id = ?", lost.cb().eventId());
    assertThat(cbRow.get("handle_result")).as("一条回调记录\"已去重\"").isEqualTo("DUPLICATE_SAME");
    assertThat(((Number) cbRow.get("fund_tx_id")).longValue()).as("指向补单那张入金单").isEqualTo(fund);
    assertThat((String) cbRow.get("message")).contains("已去重");
    assertThat(balance(c)).as("钱包仍 100.00").isEqualByComparingTo("100.00");
    assertThat(deposits(c)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event LIKE 'E-11%'", c)).as("客户不再收到通知").isEqualTo(1);
    assertThat(depositMails(c)).as("#222 审查 🟡1：迟到回调走\"已去重\"，不再发入账邮件，仍只一封").isEqualTo(1);

    // 重跑对账：这笔已入账，一致、不再记差异
    ReconOps.Batch again = recon.runTopUpDeposits(day);
    assertThat(again.diffs()).isZero();
    assertThat(again.matched()).isGreaterThanOrEqualTo(1);
  }

  /** 这位客户收到的入金到账邮件（E-11，crm-proto-gap#1 第 2 项） */
  long depositMails(long customerId) {
    return count("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = (SELECT email FROM customer WHERE id = ?) AND kind = 'CUST_DEPOSIT_RECEIVED'", customerId);
  }

  long diffAudits(long diffId) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(diffId));
  }

  // ---------------------------------------------------------------- 并发（闸门）

  @Test
  @DisplayName("必测：补单和迟到回调同时到（补单先排队）→ 只入一次：补单成功，回调记已去重、指向补单那张单；钱包 100.00、入金单 1 张")
  void 补单先到迟到回调后到只入一次() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer();
    Lost lost = lostDeposit(c, "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who f = relogin(f1);
    long d = diffId("TOPUP_MISSING", lost.depositId());
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    FakeTopUp.Callback late = TOPUP.redeliver(lost.cb());

    List<Res> out = race(GATE_CUSTOMER, c, () -> post(BASE + "/" + d + "/makeup", f).andReturn(), () -> callback.handle(late.body(), late.headers()));
    assertThat(out.get(0).code()).as("补单先排上队：成功").isEqualTo("OK");
    assertThat(balance(c)).as("只入一次").isEqualByComparingTo("100.00");
    assertThat(deposits(c)).isEqualTo(1);
    long fund = jdbc.queryForObject("SELECT handle_fund_tx_id FROM recon_diff WHERE id = ?", Long.class, d);
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id = ?", String.class, late.eventId())).isEqualTo("DUPLICATE_SAME");
    assertThat(jdbc.queryForObject("SELECT fund_tx_id FROM provider_callback WHERE event_id = ?", Long.class, late.eventId())).isEqualTo(fund);
  }

  @Test
  @DisplayName("必测：迟到回调和补单同时到（回调先排队）→ 只入一次：回调入账，补单 409 MAKEUP_DONE、整个回滚（差异还是处理中、没有补单的单）；钱包 100.00、入金单 1 张")
  void 回调先到补单后到只入一次() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer();
    Lost lost = lostDeposit(c, "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who f = relogin(f1);
    long d = diffId("TOPUP_MISSING", lost.depositId());
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    FakeTopUp.Callback late = TOPUP.redeliver(lost.cb());

    List<Res> out = race(GATE_CUSTOMER, c, () -> callback.handle(late.body(), late.headers()), () -> post(BASE + "/" + d + "/makeup", f).andReturn());
    assertThat(out.get(0).code()).isEqualTo("OK");
    assertThat(out.get(1)).as("补单晚一步：这笔已入账").isEqualTo(new Res(409, "MAKEUP_DONE"));
    assertThat(balance(c)).as("只入一次").isEqualByComparingTo("100.00");
    assertThat(deposits(c)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id = ?", String.class, late.eventId())).isEqualTo("ACCEPTED");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).as("补单回滚：差异还是处理中").isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id = ?", "makeup:" + lost.depositId())).isZero();
  }

  @Test
  @DisplayName("必测：同一差异两个补单请求同时到（领取人连点两次）→ 一张单：一个成功、一个 409 MAKEUP_DONE；别人（没领取）补单 409 DIFF_NOT_MINE；钱包 100.00")
  void 同一差异两次补单只一张() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer();
    Lost lost = lostDeposit(c, "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who f = relogin(f1);
    long d = diffId("TOPUP_MISSING", lost.depositId());
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    long audit0 = diffAudits(d);
    post(BASE + "/" + d + "/makeup", relogin(f2)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(diffAudits(d)).as("别人领的差异补单被挡，不记审计").isEqualTo(audit0);
    assertThat(deposits(c)).isZero();

    List<Res> out = race(GATE_CUSTOMER, c, () -> post(BASE + "/" + d + "/makeup", f).andReturn(), () -> post(BASE + "/" + d + "/makeup", f).andReturn());
    assertThat(out).containsExactly(new Res(200, "OK"), new Res(409, "MAKEUP_DONE"));
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE provider_event_id = ?", "makeup:" + lost.depositId())).isEqualTo(1);
    assertThat(deposits(c)).isEqualTo(1);
    assertThat(balance(c)).isEqualByComparingTo("100.00");
  }

  // ---------------------------------------------------------------- 对账口径

  @Test
  @DisplayName("AC-13-57：入金实付 100.123456、crm 入账 100.12 → 跑 TopUP 对账算一致，没有差异；同一笔回调里的金额和 TopUP 列表不一样（crm 入了 90.00）→ TOPUP_AMOUNT_MISMATCH 两边金额都记")
  void AC_13_57_实付取到分再比() throws Exception {
    long c = customer();
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(c), "100.123456").orElseThrow();
    callback.handle(cb.body(), cb.headers());
    assertThat(balance(c)).isEqualByComparingTo("100.12");
    String okId = String.valueOf(TOPUP.deposits.get(TOPUP.deposits.size() - 1).id());

    // 另一笔：TopUP 列表里 100.00，回调里说 90.00（crm 按回调入 90.00）
    TOPUP.dropNextCallbacks.set(1);
    TOPUP.deposit("tron", address(c), "100.00");
    FakeTopUp.Deposit dep = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    FakeTopUp.Callback other = TOPUP.emit("deposit", Map.of("customer_id", dep.customerId(), "chain", "tron", "address", dep.address(), "txid", dep.txid(),
        "amount", "90.00", "fee", "0.00", "time", dep.time().toString()));
    callback.handle(other.body(), other.headers());
    assertThat(balance(c)).isEqualByComparingTo("190.12");

    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    assertThat(diffId("TOPUP_AMOUNT_MISMATCH", okId)).as("100.123456 对 100.12 算一致").isNull();
    assertThat(diffId("TOPUP_MISSING", okId)).isNull();
    Long mm = diffId("TOPUP_AMOUNT_MISMATCH", String.valueOf(dep.id()));
    assertThat(mm).as("取到分不等 → 金额不一致").isNotNull();
    Map<String, Object> row = jdbc.queryForMap("SELECT crm_amount, party_amount, party_amount_raw, fund_tx_id FROM recon_diff WHERE id = ?", mm);
    assertThat((BigDecimal) row.get("crm_amount")).isEqualByComparingTo("90.00");
    assertThat((BigDecimal) row.get("party_amount")).isEqualByComparingTo("100.00");
    assertThat(row.get("party_amount_raw")).isEqualTo("100.00");
    assertThat(row.get("fund_tx_id")).isNotNull();
  }

  @Test
  @DisplayName("去重只在本客户里找：一笔链上交易（同一 txid）给两个客户的地址各打一笔（批量转账）→ 两个客户各入一次，后一个不被当成\"已入账\"")
  void 不同客户同一笔交易各入各的() throws Exception {
    long a = customer();
    long b = customer();
    FakeTopUp.Callback ca = TOPUP.deposit("tron", address(a), "30.00").orElseThrow();
    callback.handle(ca.body(), ca.headers());
    FakeTopUp.Deposit da = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    FakeTopUp.Callback cb = TOPUP.emit("deposit", Map.of("customer_id", no(b), "chain", "tron", "address", address(b), "txid", da.txid(),
        "amount", "20.00", "fee", "0.00", "time", clock.instant().toString()));
    Map<String, Object> r = callback.handle(cb.body(), cb.headers());
    assertThat(r.get("duplicate")).as("B 的到账不是 A 那笔的重复").isNotEqualTo(true);
    assertThat(balance(b)).isEqualByComparingTo("20.00");
    assertThat(deposits(b)).isEqualTo(1);
    assertThat(balance(a)).isEqualByComparingTo("30.00");
    assertThat(deposits(a)).isEqualTo(1);
  }

  @Test
  @DisplayName("冲正只标本客户的单（#118 审查）：一笔链上交易给 A、B 各入一笔，只冲正 B → B 的单标已冲正、记 TOPUP_REVERSED，A 的单、钱包、差异都不动；"
      + "回调不带客户编号时按金额挑，金额也一样就不标任何一张、记\"找不到原入金单\"人工处理")
  void 冲正只标本客户的单() throws Exception {
    long a = customer();
    long b = customer();
    FakeTopUp.Callback ca = TOPUP.deposit("tron", address(a), "30.00").orElseThrow();
    long fa = ((Number) callback.handle(ca.body(), ca.headers()).get("fundTxId")).longValue();
    String txid = TOPUP.deposits.get(TOPUP.deposits.size() - 1).txid();
    FakeTopUp.Callback cb = TOPUP.emit("deposit", Map.of("customer_id", no(b), "chain", "tron", "address", address(b), "txid", txid,
        "amount", "20.00", "fee", "0.00", "time", clock.instant().toString()));
    long fb = ((Number) callback.handle(cb.body(), cb.headers()).get("fundTxId")).longValue();

    FakeTopUp.Callback rev = TOPUP.emit("deposit.reversed", Map.of("customer_id", no(b), "chain", "tron", "txid", txid, "amount", "20.00",
        "time", clock.instant().toString(), "reason", "链上回滚"));
    callback.handle(rev.body(), rev.headers());
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id = ?", Boolean.class, fb)).as("B 的单标已冲正").isTrue();
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id = ?", Boolean.class, fa)).as("A 的单不动").isFalse();
    String noA = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, fa);
    String noB = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, fb);
    assertThat(diffId("TOPUP_REVERSED", noB)).as("B 记冲正差异").isNotNull();
    assertThat(diffId("TOPUP_REVERSED", noA)).as("A 没有冲正差异").isNull();
    assertThat(balance(a)).isEqualByComparingTo("30.00");
    assertThat(balance(b)).as("冲正不自动扣钱").isEqualByComparingTo("20.00");

    // 回调不带客户编号：金额 30.00 只对得上 A
    long c2a = customer();
    long c2b = customer();
    FakeTopUp.Callback x = TOPUP.deposit("tron", address(c2a), "30.00").orElseThrow();
    long gx = ((Number) callback.handle(x.body(), x.headers()).get("fundTxId")).longValue();
    String tx2 = TOPUP.deposits.get(TOPUP.deposits.size() - 1).txid();
    FakeTopUp.Callback y = TOPUP.emit("deposit", Map.of("customer_id", no(c2b), "chain", "tron", "address", address(c2b), "txid", tx2,
        "amount", "20.00", "fee", "0.00", "time", clock.instant().toString()));
    long gy = ((Number) callback.handle(y.body(), y.headers()).get("fundTxId")).longValue();
    FakeTopUp.Callback rev2 = TOPUP.emit("deposit.reversed", Map.of("chain", "tron", "txid", tx2, "amount", "30.00", "time", clock.instant().toString()));
    callback.handle(rev2.body(), rev2.headers());
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id = ?", Boolean.class, gx)).as("按金额挑中 30.00 那张").isTrue();
    assertThat(jdbc.queryForObject("SELECT reversed FROM fund_tx WHERE id = ?", Boolean.class, gy)).isFalse();

    // 金额也一样：不猜（共用上一段的两位客户：冲正按 txid 找单，上一段的单不相干；#196 残留标准，本类客户名单 21 不变）
    long c3a = c2a;
    long c3b = c2b;
    FakeTopUp.Callback u = TOPUP.deposit("tron", address(c3a), "25.00").orElseThrow();
    long hu = ((Number) callback.handle(u.body(), u.headers()).get("fundTxId")).longValue();
    String tx3 = TOPUP.deposits.get(TOPUP.deposits.size() - 1).txid();
    FakeTopUp.Callback v = TOPUP.emit("deposit", Map.of("customer_id", no(c3b), "chain", "tron", "address", address(c3b), "txid", tx3,
        "amount", "25.00", "fee", "0.00", "time", clock.instant().toString()));
    long hv = ((Number) callback.handle(v.body(), v.headers()).get("fundTxId")).longValue();
    FakeTopUp.Callback rev3 = TOPUP.emit("deposit.reversed", Map.of("chain", "tron", "txid", tx3, "amount", "25.00", "time", clock.instant().toString()));
    callback.handle(rev3.body(), rev3.headers());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE id IN (?, ?) AND reversed = 1", Long.class, hu, hv)).as("分不出就一张都不标").isZero();
    assertThat(jdbc.queryForObject("SELECT handle_result FROM provider_callback WHERE event_id = ?", String.class, rev3.eventId())).isEqualTo("UNKNOWN_DEPOSIT");
  }

  @Test
  @DisplayName("交易哈希写法统一（#118 审查）：BSC 迟到回调里哈希是大写带空格、补单时 TopUP 返回小写 → 认得出是同一笔，补单 409 MAKEUP_DONE，只入一次、不记审计")
  void EVM哈希大小写不同也算同一笔() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer();
    addresses.address(c, "BSC");
    String bsc = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'BSC'", String.class, c);
    TOPUP.dropNextCallbacks.set(1);
    TOPUP.deposit("bsc", bsc, "100.00");
    TOPUP.lost.remove(0);
    FakeTopUp.Deposit dep = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    assertThat(dep.txid()).startsWith("0x").isEqualTo(dep.txid().toLowerCase(java.util.Locale.ROOT));
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who f = relogin(f1);
    long d = diffId("TOPUP_MISSING", String.valueOf(dep.id()));
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    // 迟到回调：同一笔，哈希写成大写、前后带空格
    String upper = " 0x" + dep.txid().substring(2).toUpperCase(java.util.Locale.ROOT) + " ";
    FakeTopUp.Callback late = TOPUP.emit("deposit", Map.of("customer_id", no(c), "chain", "bsc", "address", bsc, "txid", upper,
        "amount", "100.00", "fee", "0.00", "time", dep.time().toString()));
    callback.handle(late.body(), late.headers());
    assertThat(balance(c)).isEqualByComparingTo("100.00");
    long audit0 = diffAudits(d);
    post(BASE + "/" + d + "/makeup", f).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MAKEUP_DONE"));
    assertThat(diffAudits(d)).as("被挡的补单不记审计").isEqualTo(audit0);
    assertThat(deposits(c)).as("只入一次").isEqualTo(1);
    assertThat(balance(c)).isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT txid FROM provider_callback WHERE event_id = ?", String.class, late.eventId())).as("入库统一成小写、去空格")
        .isEqualTo(dep.txid());
  }

  @Test
  @DisplayName("AC-13-03：TopUP 只能按客户查，一个客户查询失败 → 批次覆盖 N−1 / N，这个客户不判（它丢回调的到账不出差异）；另一个客户的缺单照样逐客户查出")
  void AC_13_03_一个客户查失败() throws Exception {
    long a = customer();
    long bad = customer();
    Lost la = lostDeposit(a, "30.00");
    Lost lb = lostDeposit(bad, "40.00");
    TOPUP.failDepositsFor.add(no(bad));
    LocalDate day = ServerTime.serverDay(clock.instant());
    long all = count("SELECT COUNT(DISTINCT customer_id) FROM deposit_address");

    ReconOps.Batch b = nextDayRecon(day);
    assertThat(b.coverageTotal()).as("M = 有入金地址的客户数").isEqualTo(all);
    assertThat(b.covered()).as("覆盖 N − 1").isEqualTo(all - 1);
    assertThat(jdbc.queryForObject("SELECT CONCAT(coverage_done, '/', coverage_total) FROM recon_batch WHERE server_day = ? AND party = 'TOPUP'", String.class, day))
        .isEqualTo((all - 1) + "/" + all);
    assertThat(diffId("TOPUP_MISSING", la.depositId())).as("查成功的客户：缺单照样查出").isNotNull();
    assertThat(diffId("TOPUP_MISSING", lb.depositId())).as("查失败的客户不判：不出假差异（也不出真的，等下次）").isNull();
  }

  // ---------------------------------------------------------------- 冲正闭环

  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";

  long perfCount(long c, LocalDate day) {
    return count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND server_day = ?", c, day);
  }

  BigDecimal perf(long c, LocalDate day, String type, long salesId) {
    return jdbc.queryForObject("SELECT COALESCE(SUM(amount), 0) FROM perf_event WHERE customer_id = ? AND server_day = ? AND event_type = ? AND sales_id = ?",
        BigDecimal.class, c, day, type, salesId);
  }

  WalletOps.State state(long c) {
    return wallet.read(c, Wallets.MAIN);
  }

  @Test
  @DisplayName("AC-04-55 AC-04-56 冲正闭环：Budi 12-09 首次入金 E3 100.00（销售张三）、60.00 出金待审批 → 12-11 E3 冲正 → F1 发起扣回 100.00、F2 通过 → F2 拒绝出金；"
      + "12-12 再入金 50.00 成为新的首次入金、不再给销售和 IB 发首次入金通知（每句期望各一条断言）")
  void AC_04_55_冲正闭环() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Staff zs = staff("sl", "张三");
    long ib = customer();
    long c = customer();
    jdbc.update("UPDATE customer SET sales_id = ?, parent_ib_id = ? WHERE id = ?", zs.id(), ib, c);
    jdbc.update("INSERT INTO sales_assignment_log (customer_id, sales_id, source, effective_from_mt5_utc, effective_to_mt5_utc, created_at)"
        + " VALUES (?,?, 'DEFAULT', NULL, NULL, UTC_TIMESTAMP(3))", c, zs.id());

    // 12-09：首次入金 E3 100.00
    FakeTopUp.Callback e3 = TOPUP.deposit("tron", address(c), "100.00").orElseThrow();
    FakeTopUp.Deposit d3 = TOPUP.deposits.get(TOPUP.deposits.size() - 1);
    long dep = ((Number) callback.handle(e3.body(), e3.headers()).get("fundTxId")).longValue();
    String depNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, dep);
    LocalDate d09 = ServerTime.serverDay(clock.instant());
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id = ?", Long.class, c)).isEqualTo(dep);
    long salesFtdNotices = count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", zs.id());
    long ibFtdNotices = count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-11_FTD'", ib);
    assertThat(salesFtdNotices).as("第一次首次入金：销售收到通知").isEqualTo(1);
    assertThat(ibFtdNotices).as("第一次首次入金：上级 IB 收到通知").isEqualTo(1);
    // 60.00 出金待审批（冻结 60.00）
    app.crm.funds.api.WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("60.00"), "b64-" + System.nanoTime());
    long wApproval = withdrawals.approvalId(w.id());
    assertThat(state(c).frozen()).isEqualByComparingTo("60.00");
    long perf09 = perfCount(c, d09);
    BigDecimal perf09Sum = jdbc.queryForObject("SELECT SUM(amount) FROM perf_event WHERE customer_id = ? AND server_day = ?", BigDecimal.class, c, d09);

    // 12-11：TopUP 发 E3 的 deposit.reversed
    clock.set(T0.plus(Duration.ofDays(2)));
    LocalDate d11 = ServerTime.serverDay(clock.instant());
    FakeTopUp.Callback rev = TOPUP.reverseDeposit(d3, "链上回滚");
    callback.handle(rev.body(), rev.headers());

    // ① 收到冲正时钱包不自动变
    assertThat(state(c).balance()).as("① 钱包不自动变：余额").isEqualByComparingTo("100.00");
    assertThat(state(c).frozen()).as("① 钱包不自动变：冻结").isEqualByComparingTo("60.00");
    // ② 对账差异"TopUP 冲正" + 高级提醒
    Long diff = diffId("TOPUP_REVERSED", depNo);
    assertThat(diff).as("② 对账差异\"TopUP 冲正\"").isNotNull();
    assertThat(count("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH' AND status = 'OPEN'", "REVERSED:" + depNo)).as("② 高级提醒").isEqualTo(1);
    // ③ 出金单"已挂起"（原因：冲正）
    assertThat(suspends.activeReasons(w.id())).as("③ 出金单已挂起，原因冲正").contains(app.crm.funds.api.WithdrawalSuspendOps.REVERSAL);
    assertThat(statusOf(wApproval)).as("③ 出金审批单挂起").isEqualTo("SUSPENDED");
    // ④ Budi 收到"入金 E3 被冲正"
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-41'", c)).as("④ 客户收到冲正通知").isEqualTo(1);
    // ⑤ FTD 清空
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id = ?", Long.class, c)).as("⑤ FTD 清空").isNull();
    // ⑥ 张三 12-11 净入金 −100.00、首次入金人数 −1，12-09 那行不改
    assertThat(perf(c, d11, "DEPOSIT_REVERSED", zs.id())).as("⑥ 张三 12-11 净入金 −100.00").isEqualByComparingTo("-100.00");
    assertThat(count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND server_day = ? AND event_type = 'FIRST_DEPOSIT_REVERSED' AND sales_id = ?", c, d11, zs.id()))
        .as("⑥ 张三 12-11 首次入金人数 −1（一条首次入金冲正）").isEqualTo(1);
    assertThat(perfCount(c, d09)).as("⑥ 12-09 那行不改：条数").isEqualTo(perf09);
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM perf_event WHERE customer_id = ? AND server_day = ?", BigDecimal.class, c, d09))
        .as("⑥ 12-09 那行不改：金额").isEqualByComparingTo(perf09Sum);

    // F1 在这条差异上发起扣回类调账 100.00
    f1 = relogin(f1);
    post(BASE + "/" + diff + "/claim", f1).andExpect(status().isOk());
    JsonNode row = getOk(BASE + "?q=" + depNo, f1).get("items").get(0);
    assertThat(row.get("actions").toString()).contains("clawback");
    long adj = body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT",
        "amount", new BigDecimal("100.00"), "source", "CLAWBACK", "reconDiffId", diff, "reason", "TopUP 冲正扣回")).andExpect(status().isOk())).get("id").asLong();
    // ⑦ 发起后差异显示"处理中·等调账审批"
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, diff)).as("⑦ 处理中·等调账审批").isEqualTo("WAITING_ADJUSTMENT");
    // ⑧ 30 分钟不释放
    clock.set(clock.instant().plus(Duration.ofMinutes(31)));
    diffService.releaseExpired();
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, diff)).as("⑧ 30 分钟不释放").isEqualTo("WAITING_ADJUSTMENT");

    // F2 通过
    f2 = relogin(f2);
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    // ⑨ 调账只扣可用（R-13-09）：余额 60.00、冻结 60.00、欠款 60.00
    assertThat(state(c).balance()).as("⑨ 余额 60.00").isEqualByComparingTo("60.00");
    assertThat(state(c).frozen()).as("⑨ 冻结 60.00").isEqualByComparingTo("60.00");
    assertThat(state(c).debt()).as("⑨ 欠款 60.00").isEqualByComparingTo("60.00");
    // ⑩ F2 通过时差异自动标已处理、出金单回待审批
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, diff)).as("⑩ 差异自动已处理").isEqualTo("DONE");
    assertThat(suspends.activeReasons(w.id())).as("⑩ 冲正挂起撤掉").doesNotContain(app.crm.funds.api.WithdrawalSuspendOps.REVERSAL);
    assertThat(statusOf(wApproval)).as("⑩ 出金单回待审批").isEqualTo("PENDING");
    // ⑪ 有欠款时那张单不能审批通过（R-05-20）
    post("/api/admin/approvals/" + wApproval + "/claim", f2).andExpect(status().isOk());
    long wAudit0 = audits(wApproval);
    post("/api/admin/approvals/" + wApproval + "/approve", f2).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("HANDLER_REJECTED")).andExpect(jsonPath("$.why").value("CUSTOMER_HAS_DEBT"));
    assertThat(audits(wApproval)).as("⑪ 没通过，不记审计").isEqualTo(wAudit0);
    assertThat(statusOf(wApproval)).as("⑪ 单子仍待审批").isNotEqualTo("APPROVED");
    // ⑫ F2 拒绝后解冻的 60.00 先还欠款：余额 0、欠款 0（S-Q31）
    post("/api/admin/approvals/" + wApproval + "/reject", f2, Map.of("reason", "有欠款，先扣回")).andExpect(status().isOk());
    assertThat(state(c).balance()).as("⑫ 余额 0").isEqualByComparingTo("0.00");
    assertThat(state(c).frozen()).as("⑫ 冻结 0").isEqualByComparingTo("0.00");
    assertThat(state(c).debt()).as("⑫ 欠款 0").isEqualByComparingTo("0.00");

    // AC-04-56：12-12 Budi 再入金 50.00
    clock.set(T0.plus(Duration.ofDays(3)));
    LocalDate d12 = ServerTime.serverDay(clock.instant());
    Instant at12 = clock.instant();
    FakeTopUp.Callback e4 = TOPUP.deposit("tron", address(c), "50.00").orElseThrow();
    long dep4 = ((Number) callback.handle(e4.body(), e4.headers()).get("fundTxId")).longValue();
    assertThat(jdbc.queryForObject("SELECT ftd_deposit_id FROM customer WHERE id = ?", Long.class, c)).as("AC-04-56 这笔成为首次入金").isEqualTo(dep4);
    assertThat(jdbc.queryForObject("SELECT ftd_at_utc FROM customer WHERE id = ?", LocalDateTime.class, c)).as("AC-04-56 FTD = 这笔到账时刻")
        .isEqualTo(LocalDateTime.ofInstant(at12, ZoneOffset.UTC));
    assertThat(perf(c, d12, "DEPOSIT", zs.id())).as("AC-04-56 张三 12-12 净入金 +50.00").isEqualByComparingTo("50.00");
    assertThat(count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND server_day = ? AND event_type = 'FIRST_DEPOSIT' AND sales_id = ?", c, d12, zs.id()))
        .as("AC-04-56 张三 12-12 首次入金人数 +1").isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ?", zs.id())).as("AC-04-56 不再给销售发首次入金通知").isEqualTo(salesFtdNotices);
    assertThat(count("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-11_FTD'", ib)).as("AC-04-56 不再给 IB 发首次入金通知").isEqualTo(ibFtdNotices);
  }
  // ---------------------------------------------------------------- 两位不同客户同时入账（#194 审查 🔴1：「回调记录」层的间隙锁 + 插入）

  /**
   * 闸门（#194 审查 🔴1 的并发用例）：入账事务"锁客户行 → 读回调记录 → 建钱包 → 建入金单 → 加钱 → … → 写回调记录"，
   * 在"加钱"（{@link WalletOps#credit}）前由 {@link HookedWalletOps} 在<b>同一个事务里</b>按主键锁这位客户的入金地址行，闸门连接先锁住两位客户的这两行；
   * 于是两笔入账都已经读过回调记录、还没写回调记录时排上队（等闸门，或排在先到的那笔后面），都排上后闸门回滚放开。
   * 不用钱包行当闸门：建钱包的 ODKU 等锁时带间隙，两个等待者放开时自己就会在钱包索引上互等（staging 代码上实测也死锁），测的就不是回调记录了。
   * 返回两边的结果：成功 OK；业务拒绝是错误码；接口请求是错误码；别的异常是"类名：信息"（死锁 1213 是 CannotAcquireLockException / DeadlockLoser…）
   */
  List<String> raceBeforeCredit(List<Long> owners, java.util.concurrent.Callable<?> first, java.util.concurrent.Callable<?> second) throws Exception {
    return race(hookedWallet.gated, owners, first, second);
  }

  /** 插占位回调记录之前过闸门的客户（{@link #raceBeforePlaceholder}） */
  final java.util.Set<Long> placeholderGated = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /**
   * 闸门挂在"插占位回调记录"（{@code TopUpCallbackService#insertPending}）之前（#194 复审 🟡1）：现在的写法是"锁客户行 → 插占位 → 加锁读回调记录"，
   * 两笔都只锁着各自的客户行时排上队；变异"占位挪到加锁读之后"时两笔都已读完同一段间隙再排队，放开后各自插 → 死锁 1213。
   * 挂在加钱之前（{@link #raceBeforeCredit}）抓不到这个变异：插和读挨着，先到的那笔已经插完，后到的只是单向等它
   */
  List<String> raceBeforePlaceholder(List<Long> owners, java.util.concurrent.Callable<?> first, java.util.concurrent.Callable<?> second) throws Exception {
    return race(placeholderGated, owners, first, second);
  }

  List<String> race(java.util.Set<Long> gated, List<Long> owners, java.util.concurrent.Callable<?> first, java.util.concurrent.Callable<?> second) throws Exception {
    try (java.sql.Connection g = app.crm.testsupport.LockWaits.connect(env)) {
      g.setAutoCommit(false);
      for (long c : owners) {
        try (java.sql.PreparedStatement ps = g.prepareStatement(GATE_ADDRESS)) {
          ps.setLong(1, c);
          ps.executeQuery().close();
        }
      }
      gated.addAll(owners);
      long t = app.crm.testsupport.LockWaits.threadId(g);
      java.util.concurrent.Future<?> f1 = pool.submit(first);
      java.util.concurrent.Future<?> f2 = pool.submit(second);
      // 后到的那笔可能排在先到的那笔后面（两位客户建钱包的 ODKU 在钱包主键的 supremum 上排队，staging 代码就这样），所以按"在等锁的事务"数
      app.crm.testsupport.LockWaits.await(env, t, () -> app.crm.testsupport.LockWaits.waitingAny(env), 2, List.of(f1, f2), "两笔入账（等闸门或排在前一笔后面）");
      assertThat(f1.isDone() || f2.isDone()).as("闸门没放开时两笔入账都应该在排队").isFalse();
      g.rollback();
      return List.of(result(f1), result(f2));
    } finally {
      gated.clear();
    }
  }

  static final String GATE_ADDRESS = "SELECT customer_id FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20' FOR UPDATE";

  @Autowired HookedWalletOps hookedWallet;

  @org.springframework.boot.test.context.TestConfiguration
  static class HookConfig {
    @org.springframework.context.annotation.Bean
    @org.springframework.context.annotation.Primary
    HookedWalletOps hookedWalletOps(@org.springframework.beans.factory.annotation.Qualifier("walletOpsImpl") WalletOps real,
        org.springframework.jdbc.core.JdbcTemplate jdbc) {
      return new HookedWalletOps(real, jdbc);
    }
  }

  /** 原样转给契约 A 的实现；{@link #gated} 里的客户第一次 credit 之前，在调用方事务里按主键锁这位客户的入金地址行（闸门见 {@link #raceBeforeCredit}） */
  static final class HookedWalletOps implements WalletOps {
    final WalletOps real;
    final org.springframework.jdbc.core.JdbcTemplate jdbc;
    final java.util.Set<Long> gated = java.util.concurrent.ConcurrentHashMap.newKeySet();

    HookedWalletOps(WalletOps real, org.springframework.jdbc.core.JdbcTemplate jdbc) {
      this.real = real;
      this.jdbc = jdbc;
    }

    @Override
    public State credit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      if (gated.remove(customerId)) jdbc.queryForList(GATE_ADDRESS, Long.class, customerId);
      return real.credit(customerId, kind, amount, fundTxId);
    }

    @Override
    public State freeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.freeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State unfreeze(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.unfreeze(customerId, kind, amount, fundTxId);
    }

    @Override
    public State settleFrozen(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.settleFrozen(customerId, kind, amount, fundTxId);
    }

    @Override
    public State claw(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.claw(customerId, kind, amount, fundTxId);
    }

    @Override
    public State debit(long customerId, String kind, BigDecimal amount, Long fundTxId) {
      return real.debit(customerId, kind, amount, fundTxId);
    }

    @Override
    public State read(long customerId, String kind) {
      return real.read(customerId, kind);
    }
  }

  static Object keep(List<Object> raw, Object o) {
    synchronized (raw) {
      raw.add(o);
    }
    return o;
  }

  /** 诊断：被拒那一笔的异常链（MockMvc 留下的 resolvedException；Spring 的锁异常消息里带出错的 SQL） */
  static String rejected(List<Object> raw) {
    StringBuilder b = new StringBuilder();
    synchronized (raw) {
      for (Object o : raw) {
        if (!(o instanceof org.springframework.test.web.servlet.MvcResult r) || r.getResolvedException() == null) continue;
        for (Throwable t = r.getResolvedException(); t != null; t = t.getCause()) {
          b.append("\n  ").append(t.getClass().getName()).append(": ").append(t.getMessage());
          if (t instanceof java.sql.SQLException q) b.append(" [errorCode ").append(q.getErrorCode()).append(']');
        }
      }
    }
    return b.length() == 0 ? "（没有异常）" : b.toString();
  }

  static String result(java.util.concurrent.Future<?> f) throws Exception {
    try {
      Object o = f.get(30, java.util.concurrent.TimeUnit.SECONDS);
      if (o instanceof org.springframework.test.web.servlet.MvcResult) return res(o).code();
      return "OK";
    } catch (java.util.concurrent.ExecutionException e) {
      Throwable c = e.getCause();
      return c instanceof app.crm.common.error.BizException b ? b.code() : c.getClass().getSimpleName() + "：" + c.getMessage();
    }
  }

  long callbacksAccepted(long c) {
    return count("SELECT COUNT(*) FROM provider_callback WHERE customer_id = ? AND handle_result = 'ACCEPTED'", c);
  }

  @Test
  @DisplayName("#194 审查 🔴1：两位新客户同时首次入金（回调）→ 都入账，不死锁；各自钱包、入金单、首次入金、回调记录各一份")
  void 两位新客户同时首次入金不死锁() throws Exception {
    long a = customer();
    long b = customer();
    FakeTopUp.Callback ca = TOPUP.deposit("tron", address(a), "10.00").orElseThrow();
    FakeTopUp.Callback cb = TOPUP.deposit("tron", address(b), "20.00").orElseThrow();
    List<String> out = raceBeforeCredit(List.of(a, b), () -> callback.handle(ca.body(), ca.headers()), () -> callback.handle(cb.body(), cb.headers()));
    assertThat(out).as("两笔都入账（以前：都读完回调记录拿着同一段间隙锁，再各自插回调记录 → 死锁 1213，一笔报错）").containsExactly("OK", "OK");
    assertThat(balance(a)).isEqualByComparingTo("10.00");
    assertThat(balance(b)).isEqualByComparingTo("20.00");
    assertThat(deposits(a)).isEqualTo(1);
    assertThat(deposits(b)).isEqualTo(1);
    assertThat(callbacksAccepted(a)).isEqualTo(1);
    assertThat(callbacksAccepted(b)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM customer WHERE id IN (?, ?) AND ftd_deposit_id IS NOT NULL", a, b)).isEqualTo(2);
  }

  @Test
  @DisplayName("#194 审查 🔴1：已有回调记录的客户再入金 + 新客户首次入金同时到 → 都入账，不死锁")
  void 老客户和新客户同时入金不死锁() throws Exception {
    long old = customer();
    FakeTopUp.Callback first = TOPUP.deposit("tron", address(old), "5.00").orElseThrow();
    callback.handle(first.body(), first.headers());
    long fresh = customer();
    FakeTopUp.Callback co = TOPUP.deposit("tron", address(old), "10.00").orElseThrow();
    FakeTopUp.Callback cn = TOPUP.deposit("tron", address(fresh), "20.00").orElseThrow();
    List<String> out = raceBeforeCredit(List.of(old, fresh), () -> callback.handle(co.body(), co.headers()), () -> callback.handle(cn.body(), cn.headers()));
    assertThat(out).as("两笔都入账，不死锁").containsExactly("OK", "OK");
    assertThat(balance(old)).isEqualByComparingTo("15.00");
    assertThat(balance(fresh)).isEqualByComparingTo("20.00");
    assertThat(callbacksAccepted(old)).isEqualTo(2);
    assertThat(callbacksAccepted(fresh)).isEqualTo(1);
  }

  @Test
  @DisplayName("#194 审查 🔴1：一位客户补单入账（DepositMakeupService）+ 另一位新客户回调入账同时到 → 都入账，不死锁")
  void 补单和别的客户回调同时到不死锁() throws Exception {
    Who f1 = who("fn", "财务F1");
    long m = customer();
    Lost lost = lostDeposit(m, "100.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who f = relogin(f1);
    long d = diffId("TOPUP_MISSING", lost.depositId());
    post(BASE + "/" + d + "/claim", f).andExpect(status().isOk());
    long n = customer();
    FakeTopUp.Callback cn = TOPUP.deposit("tron", address(n), "20.00").orElseThrow();
    List<String> out = raceBeforeCredit(List.of(m, n), () -> post(BASE + "/" + d + "/makeup", f).andReturn(), () -> callback.handle(cn.body(), cn.headers()));
    assertThat(out).as("补单、回调都入账，不死锁").containsExactly("OK", "OK");
    assertThat(balance(m)).isEqualByComparingTo("100.00");
    assertThat(balance(n)).isEqualByComparingTo("20.00");
    assertThat(jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, d)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("#194 复审 🟡1：两位不同客户的补单同时做（两个财务各补一条差异）→ 都入账，不死锁；各自钱包、入金单、补单回调记录各一份")
  void 两位客户的补单同时做不死锁() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long a = customer();
    long b = customer();
    Lost la = lostDeposit(a, "30.00");
    Lost lb = lostDeposit(b, "40.00");
    LocalDate day = ServerTime.serverDay(clock.instant());
    nextDayRecon(day);
    Who fa = relogin(f1);
    Who fb = relogin(f2);
    long da = diffId("TOPUP_MISSING", la.depositId());
    long db = diffId("TOPUP_MISSING", lb.depositId());
    post(BASE + "/" + da + "/claim", fa).andExpect(status().isOk());
    post(BASE + "/" + db + "/claim", fb).andExpect(status().isOk());
    List<Object> raw = new java.util.ArrayList<>();
    List<String> out = raceBeforePlaceholder(List.of(a, b), () -> keep(raw, post(BASE + "/" + da + "/makeup", fa).andReturn()),
        () -> keep(raw, post(BASE + "/" + db + "/makeup", fb).andReturn()));
    // CI 偶发一次 STATE_CHANGED（dba62709，本地 0/10 复现不出）：失败时带上被回滚那一笔的异常（含出错的 SQL）和库里最近的 1213，好定位是哪一句
    assertThat(out).as(() -> "两笔补单都入账（补单占位插入挪到加锁读回调记录之后：两边都读完同一段间隙再各自插 → 死锁 1213）；"
        + "被拒那一笔：" + rejected(raw)).containsExactly("OK", "OK");
    assertThat(balance(a)).isEqualByComparingTo("30.00");
    assertThat(balance(b)).isEqualByComparingTo("40.00");
    assertThat(deposits(a)).isEqualTo(1);
    assertThat(deposits(b)).isEqualTo(1);
    assertThat(callbacksAccepted(a)).isEqualTo(1);
    assertThat(callbacksAccepted(b)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recon_diff WHERE id IN (?, ?) AND status = 'DONE'", Integer.class, da, db)).isEqualTo(2);
  }
}
