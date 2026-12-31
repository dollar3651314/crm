package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Approval;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.tradeacct.internal.MtLeverageService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * B2-4 改杠杆：提交即建审批单、审批中不能重复提交、通过后提交才发送、三态落库、不明只查不重发、驳回留状态。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-lev", "mt.gateway.token=test-token"})
@ActiveProfiles("test")
class MtLeverageDbTest {
  /** 假网关：核对 user/update 只带 login、leverage（技术方案 04-2 "只改一项"），见 {@link FakeGateway} */
  static final FakeGateway GW = FakeGateway.start("test-token");

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", GW::url);
  }

  @Autowired
  MtLeverageService service;
  @Autowired
  app.crm.common.dispatch.AfterCommitDispatcher dispatcher;

  /** crm-async-dispatch#1：档位内 / 审批通过后发 MT5 交给了发送线程，等它做完再看结果（只等、不改断言） */
  private void idle() {
    app.crm.testsupport.DispatchIdle.await(dispatcher);
  }
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  org.springframework.core.env.Environment env;

  long customerId;

  @BeforeEach
  void setUp() {
    clean();
    GW.reset();
    String email = "lev" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email.toLowerCase(), "$2a$10$abcdefghijklmnopqrstuv", "CN", "杠杆用例",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 13, 2, 0)));
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
        8_200_001L, customerId, "real\\standard", 100, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    assertThat(GW.badParams).as("发给网关的参数名 / 取值都要是模拟器认的").isEmpty();
    clean();
  }

  private void clean() {
    jdbc.update("DELETE FROM mt_leverage_order");
    jdbc.update("DELETE FROM approval WHERE type='MT_LEV'");
    jdbc.update("DELETE FROM mt_account WHERE login >= 8200000 AND login < 8300000");
    jdbc.update("DELETE FROM mt_change");
    jdbc.update("DELETE FROM customer_notice WHERE customer_id IN (SELECT id FROM customer WHERE email_lc LIKE 'levkh-%@example.test')");
    jdbc.update("DELETE FROM customer WHERE email_lc LIKE 'levkh-%@example.test'");
  }

  private long approvalIdOf(String orderNo) {
    return jdbc.queryForObject("SELECT id FROM approval WHERE type='MT_LEV' AND ref_id=?", Long.class, orderNo);
  }

  private Approval approval(long id) {
    return jdbc.query("SELECT id, approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status FROM approval WHERE id=?",
        rs -> rs.next() ? new Approval(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6),
            rs.getString(7), ((Number) rs.getObject(8)).longValue(), rs.getString(9), rs.getString(10), null, null, null, null, null, null, null, null) : null, id);
  }

  @Test
  @DisplayName("提交改杠杆：单 PENDING、审批单 MT_LEV 同事务建好、记录原杠杆")
  void applyCreatesApproval() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, "想加仓", "127.0.0.1");
    idle();
    assertThat(r.get("from")).isEqualTo(100);
    assertThat(r.get("to")).isEqualTo(200);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("PENDING");
    assertThat(approvalIdOf((String) r.get("orderNo"))).isNotNull();
    assertThat(jdbc.queryForObject("SELECT review_perm FROM approval_type WHERE type='MT_LEV'", String.class)).isEqualTo("SP-03");
  }

  @Test
  @DisplayName("AC-15-05 审批中不能重复提交；杠杆没变直接拒")
  void duplicateBlocked() {
    service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 300, null, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("LEVERAGE_PENDING"));
    assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 100, null, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isIn("LEVERAGE_SAME", "LEVERAGE_PENDING"));
  }

  @Test
  @DisplayName("AC-15-04 a 审批通过：提交之后才发送，成功 DONE，本方变更记为 CRM")
  void approvedThenSent() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    String status = service.send(orderId);
    assertThat(status).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, orderId)).isEqualTo("DONE");
    var change = jdbc.queryForMap("SELECT source, field, before_value, after_value FROM mt_change WHERE login=8200001 AND field='leverage'");
    assertThat(change.get("source")).isEqualTo("CRM");
    assertThat(change.get("before_value")).isEqualTo("100");
    assertThat(change.get("after_value")).isEqualTo("200");
  }

  @Test
  @DisplayName("B7-2 恢复数据待确认：已通过的单不发 user/update（留在已通过，确认后扫描再发）；新提交 409 RESTORE_PENDING、不建单、审计不变")
  void restorePending() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
    try {
      int calls = GW.calls.size();
      assertThat(service.send(orderId)).isEqualTo("APPROVED");
      service.scanStale();
      assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, orderId)).isEqualTo("APPROVED");
      assertThat(GW.calls).as("网关 0 次").hasSize(calls);
      long orders = jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE customer_id=?", Long.class, customerId);
      long audits = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
      assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 300, null, null))
          .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("RESTORE_PENDING"));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE customer_id=?", Long.class, customerId)).isEqualTo(orders);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).isEqualTo(audits);
    } finally {
      jdbc.update("DELETE FROM restore_state");
    }
  }

  @Test
  @DisplayName("AC-15-06 明确拒绝：单 REFUSED，不再重发")
  void refused() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    GW.updateMode.set("REFUSED");
    assertThat(service.send(orderId)).isEqualTo("REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, orderId)).isEqualTo("REFUSED");
  }

  @Test
  @DisplayName("结果不明：只查不重发；查到杠杆已是目标值才转完成")
  void unknownThenCheck() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long orderId = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", orderId);
    GW.updateMode.set("UNKNOWN");
    assertThat(service.send(orderId)).isEqualTo("UNKNOWN");
    GW.leverage.set(100);
    assertThat(service.check(orderId).get("status")).isEqualTo("UNKNOWN");
    GW.leverage.set(200);
    assertThat(service.check(orderId).get("status")).isEqualTo("DONE");
  }

  @Test
  @DisplayName("AC-15-04 b 驳回：单 REJECTED，终态；不能再人工改；原因、驳回原因里的钱包地址在后台列表和门户都只留前 6 后 4（LB-11）")
  void rejected() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, "钱包 0X52908400098527886E0F7030069857D2E4169EE7 有风险", null);
    idle();
    long id = (Long) r.get("orderId");
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      var h = new app.crm.tradeacct.internal.MtLeverageApprovalHandler(jdbc, service, java.time.Clock.systemUTC(), customers);
      Approval a = approval(approvalIdOf((String) r.get("orderNo")));
      Object subject = h.lockSubject(a);
      h.onRejected(a, null, "风险", subject);
    });
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("REJECTED");
    // LB-11（crm-scope-fix#3 遗留 ④）：驳回原因由审批中心写在审批单上（这里直接调处理器，按审批中心的写法补上）
    jdbc.update("UPDATE approval SET result_reason = ? WHERE id = ?", "地址 Ｔvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv 不对", approvalIdOf((String) r.get("orderNo")));
    var want = org.assertj.core.groups.Tuple.tuple("钱包 0X5290…9EE7 有风险", "地址 Tvd9ER…eSZv 不对");
    assertThat(service.adminOrders(null, app.crm.common.web.Paging.of(20, null), 21)).filteredOn(m -> r.get("orderNo").equals(m.get("orderNo")))
        .extracting(m -> m.get("reason"), m -> m.get("rejectReason")).containsExactly(want);
    assertThat(service.orders(customerId, false, null, 20)).extracting(m -> m.get("reason"), m -> m.get("rejectReason")).containsExactly(want);
  }

  @Test
  @DisplayName("AC-15-54 b 🔴G：SENDING 超 30 秒扫描转 UNKNOWN")
  void staleSendingBecomesUnknown() {
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, sent_at)"
        + " VALUES ('LEV-T-STALE',?,8200001,100,200,'SENDING',?,?)", customerId, LocalDateTime.now().minusMinutes(5), LocalDateTime.now().minusMinutes(5));
    assertThat(service.scanStale()).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no='LEV-T-STALE'", String.class)).isEqualTo("UNKNOWN");
  }

  @Test
  @DisplayName("🟡10：发送成功同事务更新账号快照杠杆")
  void doneUpdatesSnapshot() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long id = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", id);
    assertThat(service.send(id)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).isEqualTo(200);
  }

  // ------------------------------------------------------------------ 第 2 轮复审后补

  private void typed(String code) {
    jdbc.update("UPDATE mt_account SET account_type_code=? WHERE login=8200001", code);
  }

  @Test
  @DisplayName("AC-15-51 🟡6 / R-15-01：账号类型档位内直接改——不建审批单，提交后发 user/update（只带 login、leverage），完成并更新快照")
  void withinTierGoesStraightThrough() {
    typed("STANDARD");
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 500, null, "127.0.0.1");
    idle();
    assertThat(r.get("direct")).isEqualTo(true);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type='MT_LEV' AND ref_id=?", Long.class, r.get("orderNo"))).isZero();
    assertThat(GW.params("user/update")).containsExactly(Map.of("login", 8_200_001L, "leverage", 500L));
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).isEqualTo(500);
    // 档位外（STANDARD 没有 300）照样走审批
    Map<String, Object> out = service.apply(customerId, 8_200_001L, 300, null, null);
    idle();
    assertThat(out.get("direct")).isEqualTo(false);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, out.get("orderId"))).isEqualTo("PENDING");
    assertThatThrownBy(() -> service.apply(customerId, 8_200_001L, 2000, null, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("LEVERAGE_INVALID"));
  }

  @Test
  @DisplayName("🔴I：客户没填姓名，档位外改杠杆建审批单不 500，发起人名字和审计一样用客户号")
  void blankNameDoesNotBreakApproval() {
    jdbc.update("UPDATE customer SET name=NULL WHERE id=?", customerId);
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 300, null, null);
    idle();
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, customerId);
    assertThat(jdbc.queryForObject("SELECT initiator_name FROM approval WHERE type='MT_LEV' AND ref_id=?", String.class, r.get("orderNo"))).isEqualTo(no);
    assertThat(jdbc.queryForObject("SELECT actor_name FROM audit_log WHERE object_type='mt_leverage_order' AND object_id=? ORDER BY id DESC LIMIT 1",
        String.class, String.valueOf(r.get("orderId")))).isEqualTo(no);
  }

  @Test
  @DisplayName("🟡7：MT5 明确拒绝、人工标失败，都把本方待对账记录作废（IGNORED）")
  void refusedAndManualVoidLocalChange() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    long id = (Long) r.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", id);
    GW.updateMode.set("REFUSED");
    assertThat(service.send(id)).isEqualTo("REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_change WHERE order_ref=?", String.class, r.get("orderNo"))).isEqualTo("IGNORED");

    Map<String, Object> r2 = service.apply(customerId, 8_200_001L, 300, null, null);
    idle();
    long id2 = (Long) r2.get("orderId");
    jdbc.update("UPDATE mt_leverage_order SET status='APPROVED' WHERE id=?", id2);
    GW.updateMode.set("UNKNOWN");
    assertThat(service.send(id2)).isEqualTo("UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_change WHERE order_ref=?", String.class, r2.get("orderNo"))).as("不明时保持在途").isEqualTo("NEW");
    service.manual(id2, "REFUSED");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_change WHERE order_ref=?", String.class, r2.get("orderNo"))).isEqualTo("IGNORED");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).as("失败不动快照").isEqualTo(100);
  }

  @Test
  @DisplayName("AC-15-07 🔴G：已通过超过 60 秒还没发出去的扫描重发；不明的查询后发出 30 分钟还不明转待人工，待人工能人工标完成")
  void scanResendsApprovedAndEscalatesUnknown() {
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, approved_at)"
        + " VALUES ('LEV-T-APPR',?,8200001,100,200,'APPROVED',UTC_TIMESTAMP(3) - INTERVAL 2 MINUTE,UTC_TIMESTAMP(3) - INTERVAL 2 MINUTE)", customerId);
    assertThat(service.scanStale()).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no='LEV-T-APPR'", String.class)).isEqualTo("DONE");
    assertThat(GW.params("user/update")).containsExactly(Map.of("login", 8_200_001L, "leverage", 200L));

    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, approved_at, sent_at)"
        + " VALUES ('LEV-T-UNK',?,8200001,200,300,'UNKNOWN',UTC_TIMESTAMP(3) - INTERVAL 40 MINUTE,UTC_TIMESTAMP(3) - INTERVAL 40 MINUTE,"
        + " UTC_TIMESTAMP(3) - INTERVAL 31 MINUTE)", customerId);
    GW.leverage.set(200); // MT5 里还是旧值
    service.scanStale();
    assertThat(GW.params("user/get")).containsExactly(Map.of("login", 8_200_001L));
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no='LEV-T-UNK'", String.class)).isEqualTo("MANUAL");
    assertThat(GW.params("user/update")).as("不明只查不重发").hasSize(1);
    // 已转待人工：扫描不再查它（只扫不明的单）
    service.scanStale();
    assertThat(GW.params("user/get")).hasSize(1);
    long unk = jdbc.queryForObject("SELECT id FROM mt_leverage_order WHERE order_no='LEV-T-UNK'", Long.class);
    service.manual(unk, "DONE");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).isEqualTo(300);
  }

  @Test
  @DisplayName("AC-15-51 🔴G：不明的单 MT5 里已是目标杠杆 → 扫描转完成，不进待人工")
  void scanFindsTargetLeverage() {
    jdbc.update("INSERT INTO mt_leverage_order (order_no, customer_id, login, from_leverage, to_leverage, status, created_at, approved_at, sent_at)"
        + " VALUES ('LEV-T-UNK2',?,8200001,100,200,'UNKNOWN',UTC_TIMESTAMP(3) - INTERVAL 40 MINUTE,UTC_TIMESTAMP(3) - INTERVAL 40 MINUTE,"
        + " UTC_TIMESTAMP(3) - INTERVAL 31 MINUTE)", customerId);
    GW.leverage.set(200);
    assertThat(service.scanStale()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE order_no='LEV-T-UNK2'", String.class)).isEqualTo("DONE");
  }

  // ------------------------------------------------------------------ R-15-06：超时先查，不是新值重发一次

  @Autowired
  java.util.List<app.crm.home.api.TodoSource> todoSources;

  private void approveViaHandler(String orderNo) {
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      var h = new app.crm.tradeacct.internal.MtLeverageApprovalHandler(jdbc, service, java.time.Clock.systemUTC(), customers);
      Approval a = approval(approvalIdOf(orderNo));
      h.onApproved(a, null, h.lockSubject(a));
    });
    idle();
  }

  private long manualTodo() {
    var cs = new app.crm.admin.api.AdminContext(1, "cs", "cs@example.test", "cs", java.util.Set.of("SP-09", "SP-03"), "127.0.0.1", "hash", false);
    return todoSources.stream().filter(t -> "MT_MANUAL".equals(t.source())).flatMap(t -> t.items(cs).stream())
        .filter(i -> String.valueOf(i.link()).startsWith("/mt5/leverage")).count();
  }

  @Test
  @DisplayName("AC-15-01 R-15-06 超档位 1:1000：待审 → 客服通过 → 第一次 update 超时、查到仍是 1:100 → 重发成功；update 共 2 次、杠杆 1:1000、客户收到站内信")
  void timeoutStillOldThenResendSucceeds() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 1000, null, null);
    idle();
    long id = (Long) r.get("orderId");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("PENDING");
    assertThat(GW.params("user/update")).as("审批前不发").isEmpty();
    GW.updateQueue.add("UNKNOWN");
    GW.leverage.set(100);
    approveViaHandler((String) r.get("orderNo"));
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("DONE");
    assertThat(GW.params("user/update")).containsExactly(Map.of("login", 8_200_001L, "leverage", 1000L), Map.of("login", 8_200_001L, "leverage", 1000L));
    assertThat(GW.params("user/get")).containsExactly(Map.of("login", 8_200_001L));
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=8200001", Integer.class)).isEqualTo(1000);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id=?", Long.class, customerId)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-15-07 R-15-06 update 超时、查到不是新值、重发又超时：update 共 2 次、状态不明；发出 30 分钟后扫描转待人工（只查不再发），客服待办 +1")
  void timeoutResendTimeoutThenManual() {
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 1000, null, null);
    idle();
    long id = (Long) r.get("orderId");
    long before = manualTodo();
    GW.updateMode.set("UNKNOWN");
    GW.leverage.set(100);
    approveViaHandler((String) r.get("orderNo"));
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT error_code FROM mt_leverage_order WHERE id=?", String.class, id)).startsWith("RESENT_");
    assertThat(GW.params("user/update")).hasSize(2);
    jdbc.update("UPDATE mt_leverage_order SET sent_at=UTC_TIMESTAMP(3) - INTERVAL 31 MINUTE, checked_at=NULL WHERE id=?", id);
    service.scanStale();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, id)).isEqualTo("MANUAL");
    assertThat(GW.params("user/update")).as("转待人工前只查不重发").hasSize(2);
    assertThat(manualTodo()).isEqualTo(before + 1);
  }

  @Test
  @DisplayName("AC-15-51 R-15-06 档位内 1:200：第一次 update 超时、查到已是 1:200 → 不用审、单子完成，update 只调 1 次")
  void withinTierTimeoutAlreadyApplied() {
    typed("STANDARD");
    GW.updateQueue.add("UNKNOWN");
    GW.leverage.set(200);
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    assertThat(r.get("direct")).isEqualTo(true);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("DONE");
    assertThat(GW.params("user/update")).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type='MT_LEV' AND ref_id=?", Long.class, r.get("orderNo"))).isZero();
  }

  @Test
  @DisplayName("AC-15-54 a R-15-05：update 回白名单外的非 0 码（网关判不明），查到仍是 1:100 → 不判失败，重发一次成功；网关断开查不到的只记不明、不重发")
  void nonWhitelistCodeResendsOnce() {
    typed("STANDARD");
    GW.updateQueue.add("UNKNOWN");
    GW.leverage.set(100);
    Map<String, Object> r = service.apply(customerId, 8_200_001L, 200, null, null);
    idle();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("DONE");
    assertThat(GW.params("user/update")).hasSize(2);
    // 查不到（user/get 失败）：不重发，留不明给扫描只查
    GW.calls.clear();
    GW.leverage.set(0);
    GW.updateQueue.add("UNKNOWN");
    Map<String, Object> r2 = service.apply(customerId, 8_200_001L, 500, null, null);
    idle();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r2.get("orderId"))).isEqualTo("UNKNOWN");
    assertThat(GW.params("user/update")).hasSize(1);
  }

  @Test
  @DisplayName("🟡5 真并发：8 个请求同时给同一账号提交改杠杆，在客户行上排队，每轮只有 1 张单（5 轮；闸门 + data_lock_waits）")
  void concurrentApplyCreatesOneOrder() throws Exception {
    int threads = 8;
    int pool = env.getProperty("spring.datasource.hikari.maximum-pool-size", Integer.class, 10);
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 5; round++) {
        jdbc.update("DELETE FROM mt_leverage_order WHERE login=8200001");
        jdbc.update("DELETE FROM approval WHERE type='MT_LEV'");
        List<Future<String>> fs = new ArrayList<>();
        try (RowGate gate = RowGate.customer(env, customerId)) {
          for (int i = 0; i < threads; i++) {
            int to = 200 + i * 10; // 都在档位外（账号没有类型）：走审批路径
            fs.add(ex.submit(() -> {
              try {
                service.apply(customerId, 8_200_001L, to, "并发", null);
                return "OK";
              } catch (BizException e) {
                return e.code();
              }
            }));
          }
          // 连接池只有 pool 个：最多这么多个事务同时排在客户行上，其余的在等连接
          gate.await(Math.min(threads, pool), fs);
        }
        List<String> out = new ArrayList<>();
        for (Future<String> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
        assertThat(out).as("第 " + (round + 1) + " 轮：" + out).containsOnlyOnce("OK");
        assertThat(out.stream().filter("LEVERAGE_PENDING"::equals).count()).as("第 " + (round + 1) + " 轮：" + out).isEqualTo(threads - 1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login=8200001", Long.class)).as("第 " + (round + 1) + " 轮单数").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type='MT_LEV'", Long.class)).as("第 " + (round + 1) + " 轮审批单数").isEqualTo(1);
      }
    } finally {
      ex.shutdownNow();
    }
  }
}
