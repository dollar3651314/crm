package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.audit.Audit;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.contract.ScopedRestoreConversion;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.funds.withdraw.WithdrawalRepo;
import app.crm.payment.deposit.TopUpCallbackService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.recon.api.ReconDiffs;
import app.crm.restore.api.RestoreConversion;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 第 7 批 B7-3：资金管理 › 恢复核对（任务书 -3 B7-3；说明书 R-43-02、R-43-03；AC-43-01、AC-43-09、AC-43-11）。
 * 主流程：恢复后（restore.pending）财务打开核对页 → 看到待财务确认的出金（恢复前状态、最后发出、门槛、恢复后收到的 TopUP 回调）、
 * 标了待核对的审批中出金 → 已付 / 终态失败 / 查不到三种结论各走一遍、其他类标已核对 → 清单计数全部核完。
 * 只用假 TopUP（FakeTopUp，回调不自动投递）；时间用可设定时钟；并发用闸门（另一条连接锁住钱包行）+ data_lock_waits。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-restore-check")
class RestoreCheckTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/funds/restore-check";
  static final String GATE_WALLET = "SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN' FOR UPDATE";
  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("rc-key", "rc-secret", new Clock() {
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
    r.add("crm.payment.topup.key", () -> "rc-key");
    r.add("crm.payment.topup.secret", () -> "rc-secret");
  }

  @Autowired TopUpCallbackService callback;
  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired WithdrawalPayoutService svc;
  @Autowired List<RestoreConversion> conversions;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;
  @Autowired ReconDiffs reconDiffs;
  @Autowired WithdrawalRepo wrepo;

  @BeforeEach
  void setUpTopUp() {
    now = clock;
    TOPUP.reset();
    jdbc.update("DELETE FROM restore_state");
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    now = Clock.systemUTC();
    jdbc.update("DELETE FROM restore_state");
  }

  // ---------------------------------------------------------------- 造数据

  long customer(String amount) {
    String email = "b73-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    new TransactionTemplate(txm).executeWithoutResult(s -> wallet.credit(id, Wallets.MAIN, new BigDecimal(amount), null));
    return id;
  }

  /** 提交 → 领取、通过（接口）→ 付款中（已发 TopUP）；TopUP 余额不够时是待付款 */
  WithdrawalPayoutOps.View approved(long c, String amount, Who approver) throws Exception {
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal(amount), "b73-" + System.nanoTime());
    long aid = withdrawals.approvalId(w.id());
    post("/api/admin/approvals/" + aid + "/claim", approver).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", approver).andExpect(status().isOk());
    return withdrawals.get(w.id());
  }

  /** 恢复：restore_state 一行（恢复命令时刻 = 现在），再跑启动转换（只留这几位客户的改动） */
  void restore(long... keep) {
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)",
        Timestamp.valueOf(utc(clock.instant())), Timestamp.valueOf(utc(clock.instant().minus(Duration.ofHours(2)))));
    Map<Long, Object[]> others = ScopedRestoreConversion.snapshotOthers(jdbc, keep);
    new TransactionTemplate(txm).executeWithoutResult(s -> ScopedRestoreConversion.convertAll(conversions));
    ScopedRestoreConversion.restoreOthers(jdbc, others);
  }

  static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }

  /** 服务器时间（核对时刻按服务器时间填） */
  static String wall(Instant t) {
    return ServerTime.toWall(t).toString();
  }

  Map<String, Object> verdict(String v, String ref, Instant checked) {
    Map<String, Object> b = new HashMap<>();
    b.put("verdict", v);
    if (ref != null) b.put("topupRef", ref);
    b.put("checkedAt", wall(checked));
    if ("PAID".equals(v)) b.put("txHash", "0xb73paid");
    return b;
  }

  String statusOf(long id) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id);
  }

  WalletOps.State state(long c) {
    return wallet.read(c, Wallets.MAIN);
  }

  /** 数整张 audit_log 前先等发送线程做完（crm-flaky-audit#2，#321 审查 🟡2：approved() 审批通过后发 TopUP；post() 已经等过，这里再等一次，计数不依赖基类写法） */
  long audits() {
    app.crm.testsupport.DispatchIdle.await(dispatcher);
    return count("SELECT COUNT(*) FROM audit_log");
  }

  long checks(long id) {
    return count("SELECT COUNT(*) FROM restore_payout_check WHERE fund_tx_id = ?", id);
  }

  JsonNode row(JsonNode page, String group, long id) {
    for (JsonNode n : page.get(group)) if (n.get("id").asLong() == id) return n;
    return null;
  }

  void deliver(FakeTopUp.Callback cb) {
    callback.handle(cb.body(), cb.headers());
  }

  /** 收尾：标再发 / 审批中的单由客户撤回（闸门关了才能撤），不给别的用例留待付款 / 待审批单 */
  void cleanup(long c, long... ids) {
    jdbc.update("DELETE FROM restore_state");
    for (long id : ids) {
      String s = statusOf(id);
      if ("WAIT_PAYMENT".equals(s) && svc.activeReasons(id).isEmpty()) {
        // 客户只能撤挂起中的待付款：先挂一个原因（只为收尾）
        new TransactionTemplate(txm).executeWithoutResult(t -> svc.add(id, "RISK", Audit.Actor.system()));
      }
      if ("WAIT_PAYMENT".equals(s) || "PENDING".equals(s)) {
        new TransactionTemplate(txm).executeWithoutResult(t -> svc.withdrawByCustomer(c, id, "127.0.0.1"));
      }
      assertThat(statusOf(id)).as("收尾：客户撤回").isIn("WITHDRAWN", "DONE", "REFUNDED");
    }
  }

  // ---------------------------------------------------------------- 主流程

  @Test
  @DisplayName("B7-3 主流程：恢复后财务打开核对页 → 待财务确认的出金带恢复前状态、最后发出、门槛、恢复后回调；审批中的出金在待核对里 → "
      + "已付（已完成、结算、业绩）/ 终态失败（退回钱包）/ 查不到（过门槛后标再发、回待付款）各一张 + 审批中标已核对 → 计数全部核完，每条记高危审计")
  void mainFlow() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("10000.00");
    WithdrawalPayoutOps.View paid = approved(c, "100.00", f);
    WithdrawalPayoutOps.View failed = approved(c, "200.00", f);
    WithdrawalPayoutOps.View lost = approved(c, "300.00", f);
    long c2 = customer("1000.00");
    WithdrawalPayoutOps.View approving = withdrawals.submit(c2, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b73-" + System.nanoTime());
    assertThat(paid.status()).isEqualTo("PAYING");
    Instant sent = clock.instant();
    clock.advance(Duration.ofHours(1));
    restore(c, c2);
    FakeTopUp.Callback done = TOPUP.moveWithdrawal(paid.payoutNo(), "completed", "0xb73cb", null);
    deliver(done);
    f = relogin(f);

    JsonNode page = getOk(BASE, f);
    assertThat(page.get("present").asBoolean()).isTrue();
    assertThat(page.get("pending").asBoolean()).isTrue();
    JsonNode p = row(page, "withdrawals", paid.id());
    assertThat(p.get("status").asString()).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(p.get("prevStatus").asString()).as("恢复前：付款中").isEqualTo("PAYING");
    assertThat(p.get("lastSentAt").asString()).isEqualTo(wall(sent.truncatedTo(java.time.temporal.ChronoUnit.MILLIS)));
    assertThat(p.get("gateAt").asString()).as("门槛 = 恢复命令（晚的那个）+ 24 小时").isEqualTo(wall(clock.instant().plus(Duration.ofHours(24))));
    assertThat(p.get("canResend").asBoolean()).isFalse();
    assertThat(p.get("addressMasked").asString()).as("地址遮挡").doesNotContain(TRON_ADDRESS).startsWith(TRON_ADDRESS.substring(0, 4));
    assertThat(p.get("callbacks").size()).as("恢复后收到的回调列出来（只记录）").isEqualTo(1);
    assertThat(p.get("callbacks").get(0).get("status").asString()).isEqualTo("completed");
    assertThat(p.get("callbacks").get(0).get("held").asBoolean()).isTrue();
    assertThat(row(page, "marked", approving.id())).as("审批中的出金在待核对清单里").isNotNull();
    assertThat(statusOf(paid.id())).as("回调只记录，不改单").isEqualTo("PENDING_FIN_CONFIRM");

    long audit0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论' AND high_risk = 1");
    int req0 = TOPUP.requests.size();
    // 已付 → 已完成
    post(BASE + "/withdrawals/" + paid.id() + "/verdict", f, verdict("PAID", "TopUP W-001", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(paid.id())).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT paid_raw FROM fund_tx WHERE id = ?", String.class, paid.id())).isEqualTo("0xb73paid");
    assertThat(count("SELECT COUNT(*) FROM perf_event WHERE customer_id = ? AND event_type = 'WITHDRAW'", c)).as("业绩一条").isEqualTo(1);
    // 终态失败 → 退回钱包
    post(BASE + "/withdrawals/" + failed.id() + "/verdict", f, verdict("FAILED", "截图 failed.png", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(failed.id())).isEqualTo("REFUNDED");
    assertThat(state(c).balance()).as("已付 100 结算出去、失败 200 退回").isEqualByComparingTo("9900.00");
    assertThat(state(c).frozen()).as("只剩查不到那张 300 冻着").isEqualByComparingTo("300.00");
    // 查不到 → 过门槛后标再发
    clock.advance(Duration.ofHours(24));
    f = relogin(f);
    post(BASE + "/withdrawals/" + lost.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(lost.id())).as("回待付款，确认后 B7-4 发").isEqualTo("WAIT_PAYMENT");
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, lost.id())).isEqualTo("PENDING_CHECK");
    assertThat(TOPUP.requests.size()).as("核对不调 TopUP、标再发也不马上发").isEqualTo(req0);
    // 审批中 → 标已核对
    post(BASE + "/items/" + approving.id() + "/checked", f, Map.of("note", "审批中，恢复前后一致")).andExpect(status().isOk());
    assertThat(statusOf(approving.id())).as("标已核对不改单").isEqualTo("PENDING");

    JsonNode after = getOk(BASE, f);
    for (long id : List.of(paid.id(), failed.id(), lost.id())) {
      assertThat(row(after, "withdrawals", id).get("check").get("staffName").asString()).isEqualTo("财务F1");
    }
    assertThat(row(after, "withdrawals", paid.id()).get("check").get("verdict").asString()).isEqualTo("PAID");
    assertThat(row(after, "marked", approving.id()).get("check").get("verdict").asString()).isEqualTo("CHECKED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论' AND high_risk = 1")).as("4 条高危审计").isEqualTo(audit0 + 4);
    Map<String, Object> a = jdbc.queryForMap("SELECT actor_type, actor_name FROM audit_log WHERE action = '核对结论' AND object_id = ? ORDER BY id DESC LIMIT 1",
        String.valueOf(lost.id()));
    assertThat(a.get("actor_type")).as("经办人是员工").isEqualTo(Audit.ActorType.STAFF.name());
    assertThat(a.get("actor_name")).isEqualTo("财务F1");
    cleanup(c2, approving.id());
    cleanup(c, lost.id());
  }

  @Test
  @DisplayName("AC-43-09：门槛前 1 分钟标再发 → 409 CHECK_TOO_EARLY；过门槛不附 TopUP 记录号 → 400；附上 → 成功 + 高危审计；正好等于门槛也算过（变异 < → <= 必红）；被拒的不改单、不动钱、不记审计")
  void AC_43_09_gate() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    WithdrawalPayoutOps.View w2 = approved(c, "200.00", f);
    restore(c);
    Instant gate = clock.instant().plus(Duration.ofHours(24));
    clock.set(gate.minus(Duration.ofMinutes(1)));
    f = relogin(f);
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("CHECK_TOO_EARLY"));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a0);

    clock.set(gate.plusSeconds(1));
    f = relogin(f);
    long a1 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", null, clock.instant())).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("TOPUP_REF_REQUIRED"));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a1);

    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("WAIT_PAYMENT");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论' AND high_risk = 1 AND object_id = ?", String.valueOf(w.id()))).isEqualTo(1);
    // 核对时刻正好是门槛（不早于门槛）→ 能标再发
    post(BASE + "/withdrawals/" + w2.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", gate)).andExpect(status().isOk());
    assertThat(statusOf(w2.id())).isEqualTo("WAIT_PAYMENT");
    assertThat(state(c).frozen()).as("标再发不动钱").isEqualByComparingTo("300.00");
    cleanup(c, w.id(), w2.id());
  }

  @Test
  @DisplayName("AC-43-01：恢复后 TopUP 回调\"审核拒绝\" → 单子、冻结都不变，核对页列出这条回调；之后财务按终态失败退回钱包；回调原因、凭据、备注里的钱包地址打码（LB-11）")
  void AC_43_01_rejectedHeld() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    // 回调原因、核对凭据、备注里带钱包地址：核对页上只留前 6 后 4（LB-11，crm-scope-fix#3 遗留 ④）
    deliver(TOPUP.moveWithdrawal(w.payoutNo(), "rejected", null, "risk review 0x52908400098527886E0F7030069857D2E4169EE7"));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(state(c).frozen()).isEqualByComparingTo("100.00");
    JsonNode r = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(r.get("callbacks").get(0).get("status").asString()).isEqualTo("rejected");
    assertThat(r.get("callbacks").get(0).get("reason").asString()).isEqualTo("risk review 0x5290…9EE7");
    Map<String, Object> v = verdict("FAILED", "TopUP 审核拒绝截图 Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv.png", clock.instant());
    v.put("note", "客户钱包 5290 8400 0985 2788 6E0F 7030 0698 57D2 E416 9EE7 已拉黑");
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, v).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("REFUNDED");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(state(c).balance()).isEqualByComparingTo("1000.00");
    JsonNode check = row(getOk(BASE, f), "withdrawals", w.id()).get("check");
    assertThat(check.get("topupRef").asString()).isEqualTo("TopUP 审核拒绝截图 Tvd9ER…eSZv.png");
    assertThat(check.get("note").asString()).isEqualTo("客户钱包 529084…9EE7 已拉黑");
  }

  @Test
  @DisplayName("AC-43-11：恢复前已挂起（待付款 + 风控原因）的出金，核对页看到恢复前状态和挂起原因；标再发后回到挂起（挂起原因还在）")
  void AC_43_11_suspended() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    TOPUP.available = new BigDecimal("1.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    TOPUP.available = new BigDecimal("100000");
    assertThat(w.status()).isEqualTo("WAIT_PAYMENT");
    assertThat((boolean) new TransactionTemplate(txm).execute(s -> svc.add(w.id(), "RISK", Audit.Actor.system()))).isTrue();
    restore(c);
    JsonNode r = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(r.get("prevStatus").asString()).isEqualTo("WAIT_PAYMENT");
    assertThat(r.get("suspendReasons").get(0).asString()).isEqualTo("RISK");
    clock.advance(Duration.ofHours(25));
    f = relogin(f);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("WAIT_PAYMENT");
    assertThat(svc.activeReasons(w.id())).as("仍是挂起").containsExactly("RISK");
    cleanup(c, w.id());
  }

  // ---------------------------------------------------------------- 反例

  @Test
  @DisplayName("B7-3 TopUP 还在审核中（恢复后最后一条回调 reviewing）→ 409 TOPUP_REVIEWING，不改单、不动钱、不记审计")
  void reviewingRejected() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    deliver(TOPUP.moveWithdrawal(w.payoutNo(), "reviewing", null, null));
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 审核中", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("TOPUP_REVIEWING"));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(state(c).frozen()).isEqualByComparingTo("100.00");
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a0);
    // 收尾：TopUP 出了结果再核
    deliver(TOPUP.moveWithdrawal(w.payoutNo(), "completed", "0xb73late", null));
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("PAID", "TopUP 已付", clock.instant())).andExpect(status().isOk());
  }

  @Test
  @DisplayName("B7-3 状态已变化：已经下过结论的单再下一次 → 409 STATE_CHANGED，钱只动一次、审计不加")
  void stateChanged() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isOk());
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("PAID", "TopUP 已付", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("STATE_CHANGED"));
    assertThat(statusOf(w.id())).isEqualTo("REFUNDED");
    assertThat(state(c).balance()).isEqualByComparingTo("1000.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(checks(w.id())).isEqualTo(1);
    assertThat(audits()).as("审计不变").isEqualTo(a0);
  }

  @Test
  @DisplayName("B7-3 没有 ZJ-06（客服）→ 看核对页、下结论、标已核对都 403，不改单、不记核对、不记审计")
  void noPermission() throws Exception {
    Who f = who("fn", "财务F1");
    Who cs = who("cs", "客服");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论'");
    getAs(BASE, OFFICE_IP, cs.c()).andExpect(status().isForbidden());
    post(BASE + "/withdrawals/" + w.id() + "/verdict", cs, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isForbidden());
    post(BASE + "/items/" + w.id() + "/checked", cs, Map.of("note", "客服标已核对")).andExpect(status().isForbidden());
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(checks(w.id())).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论'")).isEqualTo(a0);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isOk());
  }

  @Test
  @DisplayName("B7-3 并发：两个财务同时给同一张下结论（已付 vs 终态失败）→ 只有一个成功、另一个 409 STATE_CHANGED；钱只动一次、只一条核对记录（闸门锁住钱包行）")
  void concurrentVerdicts() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f1);
    restore(c);
    List<Res> out = race(GATE_WALLET, c,
        () -> post(BASE + "/withdrawals/" + w.id() + "/verdict", f1, verdict("PAID", "TopUP 已付", clock.instant())).andReturn(),
        () -> post(BASE + "/withdrawals/" + w.id() + "/verdict", f2, verdict("FAILED", "TopUP 失败", clock.instant())).andReturn());
    assertThat(out).containsExactly(new Res(200, "OK"), new Res(409, "STATE_CHANGED"));
    assertThat(statusOf(w.id())).isEqualTo("DONE");
    assertThat(state(c).balance()).isEqualByComparingTo("900.00");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(checks(w.id())).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核对结论' AND object_id = ?", String.valueOf(w.id()))).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-3 没有恢复记录：核对页 present=false；下结论 409 RESTORE_NONE、不改单")
  void noRestore() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    assertThat(getOk(BASE, f).get("present").asBoolean()).isFalse();
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESTORE_NONE"));
    assertThat(statusOf(w.id())).isEqualTo("PAYING");
    assertThat(audits()).as("审计不变").isEqualTo(a0);
    deliver(TOPUP.moveWithdrawal(w.payoutNo(), "completed", "0xb73none", null));
    assertThat(statusOf(w.id())).isEqualTo("DONE");
  }

  // ---------------------------------------------------------------- #157 审查跟进（B7-3#2）

  @Test
  @DisplayName("#157 🔴1：审批中的出金先标已核对，恢复期间再审批通过 → 待财务确认（恢复前记 PENDING）→ 出金清单这张算未核、还能下终态失败；已核对和出金结论各一条")
  void checkedThenApproved() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b73-" + System.nanoTime());
    restore(c);
    post(BASE + "/items/" + w.id() + "/checked", f, Map.of("note", "审批中，恢复前后一致")).andExpect(status().isOk());
    long aid = withdrawals.approvalId(w.id());
    post("/api/admin/approvals/" + aid + "/claim", f).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(jdbc.queryForObject("SELECT restore_prev_status FROM fund_tx WHERE id = ?", String.class, w.id()))
        .as("恢复期间审批通过：恢复前记 PENDING").isEqualTo("PENDING");
    JsonNode page = getOk(BASE, f);
    JsonNode r = row(page, "withdrawals", w.id());
    assertThat(r.get("prevStatus").asString()).isEqualTo("PENDING");
    assertThat(r.get("check").isNull()).as("已核对不算出金结论").isTrue();
    int checked0 = page.get("counts").get("withdrawals").get("checked").asInt(); // 别的用例留在同一轮里的单也在计数里，只看这张带来的变化
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 无此单", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("REFUNDED");
    assertThat(state(c).frozen()).isEqualByComparingTo("0.00");
    assertThat(checks(w.id())).as("已核对一条、出金结论一条").isEqualTo(2);
    JsonNode after = getOk(BASE, f);
    assertThat(row(after, "withdrawals", w.id()).get("check").get("verdict").asString()).isEqualTo("FAILED");
    assertThat(after.get("counts").get("withdrawals").get("checked").asInt()).as("这张下了出金结论才算已核").isEqualTo(checked0 + 1);
  }

  @Test
  @DisplayName("#157 🟡1：标再发之后又一次恢复数据（新的一轮）→ 同一张单重新出现在出金清单、未核，能再下结论")
  void secondRestoreRound() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    clock.advance(Duration.ofHours(25));
    f = relogin(f);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isOk());
    jdbc.update("DELETE FROM restore_state");
    clock.advance(Duration.ofHours(1));
    restore(c);
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    clock.advance(Duration.ofHours(25));
    f = relogin(f);
    JsonNode r = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(r.get("check").isNull()).as("上一轮的结论不算这一轮").isTrue();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 终态失败", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("REFUNDED");
    assertThat(checks(w.id())).isEqualTo(2);
  }

  @Test
  @DisplayName("#157 🔴2：查回金额 / 地址对不上的单 → 页上写原因，终态失败 409 WITHDRAW_REFUND_BLOCKED，不改单、不解冻、不记核对、不记审计；已付照常")
  void failedBlockedByMismatch() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    jdbc.update("UPDATE fund_tx SET payout_mismatch = 1 WHERE id = ?", w.id());
    var blockedRow = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(blockedRow.get("failedBlockedReason").asString()).contains("对不上");
    // #327 审查 crm-review#57 🟡3/🟡4：另回原因码（前端按码翻译），查回对不上没有对账差异号
    assertThat(blockedRow.get("failedBlockedCode").asString()).isEqualTo("MISMATCH");
    assertThat(blockedRow.get("failedBlockedDiff").isNull()).isTrue();
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("WITHDRAW_REFUND_BLOCKED"))
        .andExpect(jsonPath("$.reason").value("MISMATCH"));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(state(c).frozen()).isEqualByComparingTo("100.00");
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a0);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("PAID", "TopUP 已付", clock.instant())).andExpect(status().isOk());
    assertThat(statusOf(w.id())).isEqualTo("DONE");
  }

  @Test
  @DisplayName("#157 🔴2（AC-05-54）：对账发现 TopUP 已付、差异没处理完 → 页上写原因，终态失败 409，不改单、不解冻、不记核对、不记审计")
  void failedBlockedByPaidDiff() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    var openRow = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(openRow.get("failedBlockedReason").isNull()).isTrue();
    assertThat(openRow.get("failedBlockedCode").isNull()).isTrue();
    assertThat(reconDiffs.record(new ReconDiffs.NewDiff(ServerTime.serverDay(clock.instant()), ReconDiffs.PARTY_TOPUP, ReconDiffs.PAYOUT_STATUS_MISMATCH,
        w.txNo(), c, w.id(), new BigDecimal("100.00"), new BigDecimal("100.00"), "100.00", "TopUP 对账：已付款"))).isTrue();
    long diffId = jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ? AND diff_type = ?", Long.class, w.txNo(), ReconDiffs.PAYOUT_STATUS_MISMATCH);
    var blockedRow = row(getOk(BASE, f), "withdrawals", w.id());
    assertThat(blockedRow.get("failedBlockedReason").asString()).isEqualTo("TopUP 已付款（对账差异 " + diffId + "）");
    // #327 审查 crm-review#57 🟡3/🟡4：原因码和对账差异号都回，差异号是这一条
    assertThat(blockedRow.get("failedBlockedCode").asString()).isEqualTo("PAID_DIFF");
    assertThat(blockedRow.get("failedBlockedDiff").asLong()).isEqualTo(diffId);
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("WITHDRAW_REFUND_BLOCKED"))
        .andExpect(jsonPath("$.reason").value("PAID_DIFF"))
        .andExpect(jsonPath("$.diff").value(diffId));
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(state(c).frozen()).isEqualByComparingTo("100.00");
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a0);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("PAID", "TopUP 已付", clock.instant())).andExpect(status().isOk());
  }

  @Test
  @DisplayName("#157 🟡3 数据范围：只看名下的员工（有 ZJ-06）→ 名下外的单不在页上，下结论 / 标已核对 404，不改单、不记核对、不记业务审计（各记一条越权访问，crm-batch-b#3）；名下的看得到")
  void dataScope() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    long c2 = customer("1000.00");
    WithdrawalPayoutOps.View approving = withdrawals.submit(c2, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b73-" + System.nanoTime());
    restore(c, c2);
    String name = "b73-own-" + System.nanoTime();
    jdbc.update("INSERT INTO role (name, data_scope, builtin, status, created_at) VALUES (?, 'OWN', 0, 'ACTIVE', UTC_TIMESTAMP(3))", name);
    long role = jdbc.queryForObject("SELECT id FROM role WHERE name = ?", Long.class, name);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'ZJ-06')", role);
    Staff s = staff("op", "名下财务");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, s.id());
    Who own = new Who(s, login(s, OFFICE_IP));
    JsonNode page = getOk(BASE, own);
    assertThat(row(page, "withdrawals", w.id())).isNull();
    assertThat(row(page, "marked", approving.id())).isNull();
    long a0 = audits();
    post(BASE + "/withdrawals/" + w.id() + "/verdict", own, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isNotFound());
    post(BASE + "/items/" + approving.id() + "/checked", own, Map.of("note", "看过")).andExpect(status().isNotFound());
    assertThat(statusOf(w.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(state(c).frozen()).isEqualByComparingTo("100.00");
    assertThat(checks(w.id()) + checks(approving.id())).isZero();
    // crm-batch-b#3（#328 审查 🟢2）：范围外、存在的单各记一条"越权访问"（和出金详情、划转、对账差异同一口径），业务审计照旧不记
    assertThat(audits()).as("只多了两条越权访问，没有业务审计").isEqualTo(a0 + 2);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_type = 'fund_tx' AND object_id IN (?, ?)", s.id(),
        String.valueOf(w.id()), String.valueOf(approving.id()))).as("下结论、标已核对各一条越权访问").isEqualTo(2);
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id IN (?, ?)", s.id(), c, c2);
    JsonNode mine = getOk(BASE, own);
    assertThat(row(mine, "withdrawals", w.id())).as("名下的看得到").isNotNull();
    post(BASE + "/items/" + approving.id() + "/checked", own, Map.of("note", "看过")).andExpect(status().isOk());
    post(BASE + "/withdrawals/" + w.id() + "/verdict", own, verdict("FAILED", "TopUP 失败", clock.instant())).andExpect(status().isOk());
    cleanup(c2, approving.id());
  }

  @Test
  @DisplayName("#157 🟡3：不在核对清单里的单（没打待核对标的审批中出金）标已核对 → 409 NOT_TO_CHECK，不记核对、不记审计")
  void notInList() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b73-" + System.nanoTime());
    long other = customer("10.00");
    restore(other);
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, w.id())).isEqualTo("NONE");
    long a0 = audits();
    post(BASE + "/items/" + w.id() + "/checked", f, Map.of("note", "看过")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("NOT_TO_CHECK"));
    assertThat(checks(w.id())).isZero();
    assertThat(audits()).as("审计不变").isEqualTo(a0);
    cleanup(c, w.id());
  }

  @Test
  @DisplayName("#157 🟡4：标了再发的单（restore_check 还在）恢复确认前的自动重发不捡：闸门开了 resendRound 也不发，TopUP 0 次请求、仍是待付款")
  void resendRoundSkipsMarked() throws Exception {
    Who f = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = approved(c, "100.00", f);
    restore(c);
    clock.advance(Duration.ofHours(25));
    f = relogin(f);
    post(BASE + "/withdrawals/" + w.id() + "/verdict", f, verdict("RESEND", "TopUP 查无此单", clock.instant())).andExpect(status().isOk());
    jdbc.update("UPDATE restore_state SET pending = 0");
    assertThat(wrepo.waitPaymentIds(200)).doesNotContain(w.id());
    int req0 = TOPUP.requests.size();
    svc.resendRound();
    assertThat(statusOf(w.id())).isEqualTo("WAIT_PAYMENT");
    assertThat(TOPUP.requests.size()).as("不发").isEqualTo(req0);
    cleanup(c, w.id());
  }
}
