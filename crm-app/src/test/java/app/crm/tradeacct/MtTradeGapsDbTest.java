package app.crm.tradeacct;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.approval.api.Approval;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.tradeacct.internal.MtLeverageApprovalHandler;
import app.crm.tradeacct.internal.MtLeverageService;
import app.crm.tradeacct.internal.MtLiveService;
import app.crm.tradeacct.internal.MtOpenService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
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
 * 第 2 批开户 / 改杠杆 / 改 MT5 密码的后端缺口（说明书 03、15、32 的 E-08～E-10）：客户和上级 IB 的站内信、开户成功邮件（只有登录号和服务器）、
 * 开户时间、网关断开时暂停开户、净值和持仓数、改杠杆撤回、失败 / 驳回原因。真 MySQL + 假网关（{@link FakeGateway}，真 HTTP、核对参数名）。
 * 用例名写 AC 编号（验收对照表按它登记）；每条只数本用例自己造的客户的数据。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-mt-gaps", "mt.gateway.token=test-token", "crm.mt.server-name=Broker-Test"})
@ActiveProfiles("test")
class MtTradeGapsDbTest {
  static final FakeGateway GW = FakeGateway.start("test-token");

  @DynamicPropertySource
  static void props(DynamicPropertyRegistry r) {
    r.add("CRM_GATEWAY_URL", GW::url);
  }

  @Autowired
  MtOpenService open;
  @Autowired
  MtLeverageService lev;
  @Autowired
  MtLiveService live;
  @Autowired
  MtGatewayClient gateway;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;
  @Autowired
  app.crm.common.dispatch.AfterCommitDispatcher dispatcher;

  /** crm-async-dispatch#1：档位内 / 审批通过后发 MT5 交给了发送线程，等它做完再看结果（只等、不改断言） */
  private void idle() {
    app.crm.testsupport.DispatchIdle.await(dispatcher);
  }

  long customerId;
  long ibCustomerId;
  String email;

  @BeforeEach
  void setUp() {
    clean();
    GW.reset();
    gateway.forgetStatus();
    live.forget();
    open.setPaused(false, 0);
    String ibEmail = "gapib" + System.nanoTime() + "@example.test";
    ibCustomerId = customers.create(new Customers.NewCustomer(ibEmail, ibEmail, "$2a$10$abcdefghijklmnopqrstuv", "TH", "C 测试IB", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 13, 1, 0)));
    customers.setStatus(ibCustomerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at)"
        + " VALUES (?, NULL, 1, ?, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", ibCustomerId, String.format("IB%08X", System.nanoTime() & 0xFFFFFFFFL));
    email = "gapkh" + System.nanoTime() + "@example.test";
    customerId = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", ibCustomerId, null, "推广链接", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 13, 1, 0)));
    customers.setStatus(customerId, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.now());
  }

  @AfterEach
  void tearDown() {
    assertThat(GW.badParams).as("发给网关的参数名 / 取值都要是模拟器认的").isEmpty();
    gateway.forgetStatus();
    clean();
  }

  private void clean() {
    String mine = "SELECT id FROM customer WHERE email_lc LIKE 'gap%@example.test'";
    jdbc.update("DELETE FROM mt_leverage_order WHERE customer_id IN (" + mine + ")");
    jdbc.update("DELETE FROM approval WHERE type='MT_LEV' AND initiator_type='CUSTOMER' AND initiator_id IN (" + mine + ")");
    jdbc.update("DELETE FROM account_attr_log WHERE login IN (SELECT login FROM mt_account WHERE customer_id IN (" + mine + "))");
    jdbc.update("UPDATE mt_login_pool SET status='FREE', reserved_at=NULL, sent_at=NULL, used_at=NULL, void_reason=NULL, opened_order_id=NULL"
        + " WHERE login IN (SELECT login FROM mt_open_order WHERE customer_id IN (" + mine + "))");
    jdbc.update("DELETE FROM mt_change WHERE login IN (SELECT login FROM mt_open_order WHERE customer_id IN (" + mine + "))");
    jdbc.update("DELETE FROM mt_change WHERE login IN (SELECT login FROM mt_account WHERE customer_id IN (" + mine + "))");
    jdbc.update("DELETE FROM mt_open_order WHERE customer_id IN (" + mine + ")");
    jdbc.update("DELETE FROM mt_account WHERE customer_id IN (" + mine + ")");
    jdbc.update("DELETE FROM mail_outbox WHERE to_addr LIKE 'gap%@example.test'");
    jdbc.update("DELETE FROM customer_notice WHERE customer_id IN (" + mine + ")");
    jdbc.update("UPDATE customer SET parent_ib_id = NULL WHERE email_lc LIKE 'gap%@example.test'");
    jdbc.update("DELETE FROM ib_node WHERE customer_id IN (" + mine + ")");
    // B5-9：开过户的客户有"首个真实账号"业绩事件（perf_event 只增、带外键），删不掉，留着（邮箱每次不同）
    jdbc.update("DELETE FROM customer WHERE email_lc LIKE 'gap%@example.test' AND id NOT IN (SELECT customer_id FROM perf_event)");
  }

  private List<Map<String, Object>> notices(long cid) {
    return jdbc.queryForList("SELECT event, title_zh, body_zh, body_en FROM customer_notice WHERE customer_id=? ORDER BY id", cid);
  }

  private List<Map<String, Object>> mails(String to) {
    return jdbc.queryForList("SELECT kind, subject, body FROM mail_outbox WHERE to_addr=? ORDER BY id", to);
  }

  // ------------------------------------------------------------------ 开户

  @Test
  @DisplayName("AC-03-03 开户成功：客户站内信 + 邮件只写登录号和服务器（不含密码），上级 C 收到站内信（打码名、不写登录号），开户时间写好；改主密码后收到\"已修改\"，库里查不到密码")
  void openedNotifiesCustomerAndIb() {
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, "127.0.0.1");
    assertThat(r.status()).isEqualTo("DONE");
    String login = String.valueOf(r.login());
    String initial = r.password();

    List<Map<String, Object>> mine = notices(customerId);
    assertThat(mine).extracting(m -> m.get("event")).containsExactly("E-08");
    assertThat((String) mine.get(0).get("body_zh")).contains(login, "Broker-Test").doesNotContain(initial);
    List<Map<String, Object>> mail = mails(email);
    assertThat(mail).extracting(m -> m.get("kind")).containsExactly("CUST_MT_OPENED");
    String body = (String) mail.get(0).get("body");
    assertThat(body).contains(login, "Broker-Test").doesNotContain(initial);
    // 邮件变量只有登录号、服务器：不带客户号、邮箱、姓名
    String customerNo = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id=?", String.class, customerId);
    assertThat(body).doesNotContain(customerNo, email, "Budi");

    List<Map<String, Object>> ib = notices(ibCustomerId);
    assertThat(ib).extracting(m -> m.get("event")).containsExactly("E-08");
    assertThat((String) ib.get(0).get("body_zh")).contains("B**").doesNotContain(login);
    assertThat(mails(jdbc.queryForObject("SELECT email FROM customer WHERE id=?", String.class, ibCustomerId))).as("IB 只有站内信").isEmpty();

    assertThat(jdbc.queryForObject("SELECT opened_at FROM mt_account WHERE login=?", LocalDateTime.class, r.login())).as("开户时间").isNotNull();

    open.changePassword(customerId, r.login(), "main", "Abc12345", "127.0.0.1");
    assertThat(notices(customerId)).extracting(m -> m.get("title_zh")).containsExactly("MT5 账号已开通", "MT5 主密码已修改");
    for (String pw : List.of("Abc12345", initial)) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id IN (?,?) AND (body_zh LIKE ? OR body_en LIKE ?)", Long.class,
          customerId, ibCustomerId, "%" + pw + "%", "%" + pw + "%")).as("站内信里没有密码").isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE body LIKE ? OR subject LIKE ?", Long.class, "%" + pw + "%", "%" + pw + "%"))
          .as("发件箱里没有密码").isZero();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE after_json LIKE ? OR extra_json LIKE ?", Long.class, "%" + pw + "%", "%" + pw + "%"))
          .as("审计里没有密码").isZero();
    }
  }

  @Test
  @DisplayName("AC-03-02 MT5 明确拒绝：客户站内信写大白话原因、不写错误码；门户开户单 failReason = MT5_REFUSED；再开一次用的是新登录号")
  void openRefusedNotifies() {
    GW.addMode.set("REFUSED");
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, null);
    assertThat(r.status()).isEqualTo("REFUSED");
    List<Map<String, Object>> n = notices(customerId);
    assertThat(n).extracting(m -> m.get("event")).containsExactly("E-09");
    assertThat((String) n.get(0).get("body_zh")).contains("交易服务器拒绝了这次开户").doesNotContain("MT5_REFUSED", "retcode");
    assertThat(mails(email)).as("开户没成功只有站内信").isEmpty();
    assertThat(open.customerOrders(customerId)).extracting(o -> o.get("error")).containsExactly("MT5_REFUSED");
    assertThat(app.crm.tradeacct.internal.TradeNotices.openFail("MT5_REFUSED/3")).isEqualTo(app.crm.tradeacct.internal.TradeNotices.OpenFail.MT5_REFUSED);
    GW.addMode.set("DONE");
    MtOpenService.Result again = open.openByType(customerId, "STANDARD", 100, null);
    assertThat(again.status()).isEqualTo("DONE");
    assertThat(again.login()).isNotEqualTo(r.login());
  }

  @Test
  @DisplayName("AC-03-06 网关报 MT5 断开：paused 为真、开户 409 MT_OPEN_PAUSED、不建单不占号；连上后 paused 为假；人工开关关也是 paused")
  void gatewayDownPauses() {
    GW.connected.set(false);
    gateway.forgetStatus();
    assertThat(open.paused()).isTrue();
    assertThat(open.manualPaused()).as("人工开关没动").isFalse();
    assertThatThrownBy(() -> open.openByType(customerId, "STANDARD", 100, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("MT_OPEN_PAUSED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id=?", Long.class, customerId)).isZero();
    assertThat(GW.params("user/add")).as("没调 MT5 开户").isEmpty();

    GW.connected.set(true);
    gateway.forgetStatus();
    assertThat(open.paused()).isFalse();
    open.setPaused(true, 0);
    try {
      assertThat(open.paused()).isTrue();
      assertThatThrownBy(() -> open.openByType(customerId, "STANDARD", 100, null))
          .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("MT_OPEN_PAUSED"));
    } finally {
      open.setPaused(false, 0);
    }
  }

  @Test
  @DisplayName("AC-03-52 user/add 不明、复查按登录号查到：已开户，开户调用 1 次，客户（站内信：处理中 → 已开通）和 C 都收到通知，开户时间 = 发出时刻")
  void recheckFoundNotifies() {
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, null);
    assertThat(r.status()).isEqualTo("UNKNOWN");
    assertThat(notices(customerId)).extracting(m -> m.get("title_zh")).containsExactly("开户处理中");
    jdbc.update("UPDATE mt_open_order SET checked_at = ? WHERE id = ?", LocalDateTime.now().minusMinutes(10), r.orderId());
    GW.exists.set(true);
    assertThat(open.recheckUnknown()).isGreaterThanOrEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT status FROM mt_open_order WHERE id=?", String.class, r.orderId())).isEqualTo("DONE");
    assertThat(GW.params("user/add")).hasSize(1);
    assertThat(notices(customerId)).extracting(m -> m.get("title_zh")).containsExactly("开户处理中", "MT5 账号已开通");
    assertThat(notices(ibCustomerId)).extracting(m -> m.get("event")).containsExactly("E-08");
    assertThat(mails(email)).extracting(m -> m.get("kind")).containsExactly("CUST_MT_OPENED");
    LocalDateTime sent = jdbc.queryForObject("SELECT sent_at FROM mt_open_order WHERE id=?", LocalDateTime.class, r.orderId());
    assertThat(jdbc.queryForObject("SELECT opened_at FROM mt_account WHERE login=?", LocalDateTime.class, r.login())).isEqualTo(sent);
  }

  @Test
  @DisplayName("AC-03-01 待人工核对后：a) 标已开户 → 建账号、上级 C、客户站内信；b) 另一单标作废 → 名额释放、客户站内信写\"客服核对后\"")
  void manualResultNotifies() {
    GW.addMode.set("UNKNOWN");
    MtOpenService.Result a = open.openByType(customerId, "STANDARD", 100, null);
    MtOpenService.Result b = open.openByType(customerId, "STANDARD", 100, null);
    jdbc.update("UPDATE mt_open_order SET status='MANUAL' WHERE id IN (?,?)", a.orderId(), b.orderId());
    open.manual(a.orderId(), "DONE");
    open.manual(b.orderId(), "REFUSED");
    assertThat(jdbc.queryForObject("SELECT customer_id FROM mt_account WHERE login=?", Long.class, a.login())).isEqualTo(customerId);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login=? AND effective_to_mt5_utc IS NULL", Long.class, a.login())).isEqualTo(1);
    assertThat(notices(customerId)).extracting(m -> m.get("title_zh")).containsExactly("开户处理中", "开户处理中", "MT5 账号已开通", "开户未成功");
    assertThat((String) notices(customerId).get(3).get("body_zh")).contains("客服核对后");
    assertThat(GW.params("user/add")).as("不重发").hasSize(2);
  }

  @Test
  @DisplayName("TZ-7：开户后客户被禁用，再改 MT5 密码不发站内信（看的是写通知时的状态；开户成功时已禁用不发邮件那条路径未测）")
  void disabledGetsNothing() {
    MtOpenService.Result r = open.openByType(customerId, "STANDARD", 100, null);
    customers.setStatus(customerId, Customers.DISABLED, "STAFF", 1L, LocalDateTime.now());
    long before = notices(customerId).size();
    open.changePassword(customerId, r.login(), "investor", "Inv12345a", null);
    assertThat(notices(customerId)).hasSize((int) before);
  }

  @Test
  @DisplayName("AC-15-03 净值、持仓数从网关取（user/account/get、position/get_total），10 秒内不重复取；网关断开时给 null 不报错")
  void liveEquityAndPositions() {
    GW.equity.set("1234.5");
    GW.positions.set(1);
    MtLiveService.Live l = live.of(8_100_001L);
    assertThat(l.equity()).isEqualByComparingTo("1234.50");
    assertThat(l.positions()).isEqualTo(1);
    GW.positions.set(3);
    assertThat(live.of(8_100_001L).positions()).as("10 秒内用缓存").isEqualTo(1);
    assertThat(GW.params("position/get_total")).hasSize(1);
    // crm-regression-fix-b#1 第 6 项：余额同一次取；划转后 forget(登录号) 下次马上重取
    assertThat(l.balance()).as("MT5 没回 Balance").isNull();
    GW.balance.set("601");
    live.forget(8_100_001L);
    MtLiveService.Live again = live.of(8_100_001L);
    assertThat(again.balance()).isEqualByComparingTo("601.00");
    assertThat(again.positions()).as("forget 后重取").isEqualTo(3);
    assertThat(GW.params("position/get_total")).hasSize(2);
    live.forget(8_100_002L); // 没缓存的登录号：什么都不做
    assertThat(live.of(8_100_001L).positions()).as("别的登录号的 forget 不影响").isEqualTo(3);
    assertThat(GW.params("position/get_total")).hasSize(2);
    live.forget();
    GW.connected.set(false);
    gateway.forgetStatus();
    assertThat(live.of(8_100_001L)).isNull();
  }

  // ------------------------------------------------------------------ 改杠杆

  private long account(int leverage) {
    long login = 8_100_000L + Math.floorMod(System.nanoTime(), 90_000L);
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, account_type_code, leverage, balance, credit, status, synced_at)"
        + " VALUES (?,?,?,'STANDARD',?,0,0,'ACTIVE',?)", login, customerId, "real\\standard", leverage, LocalDateTime.now());
    return login;
  }

  private Map<String, Object> portalOrder(long login) {
    return lev.orders(customerId, false, null, 50).stream().filter(o -> ((Number) o.get("login")).longValue() == login).findFirst().orElseThrow();
  }

  private Approval approvalOf(String orderNo) {
    return jdbc.query("SELECT id, approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status FROM approval"
        + " WHERE type='MT_LEV' AND ref_id=?", rs -> rs.next() ? new Approval(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getLong(8), rs.getString(9), rs.getString(10), null, null, null, null, null, null, null, null) : null, orderNo);
  }

  @Test
  @DisplayName("AC-15-04 a 超档位申请（种子 STANDARD 档位 100/200/500/1000，用 1:300）→ 审批通过 → 发送成功：单完成、杠杆 1:300、客户收到站内信")
  void approvedDoneNotifies() {
    long login = account(100);
    Map<String, Object> r = lev.apply(customerId, login, 300, null, null);
    assertThat(r.get("direct")).isEqualTo(false);
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      MtLeverageApprovalHandler h = new MtLeverageApprovalHandler(jdbc, lev, java.time.Clock.systemUTC(), customers);
      Approval a = approvalOf((String) r.get("orderNo"));
      h.onApproved(a, null, h.lockSubject(a));
    });
    idle();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("DONE");
    assertThat(GW.params("user/update")).hasSize(1);
    assertThat(notices(customerId)).extracting(m -> m.get("body_zh")).containsExactly("MT5 " + login + " 的杠杆已改成 1:300。");
  }

  @Test
  @DisplayName("AC-15-04 b 客服驳回：单已驳回、客户站内信带原因、门户列表 rejectReason、杠杆不变")
  void rejectedNotifiesWithReason() {
    long login = account(100);
    Map<String, Object> r = lev.apply(customerId, login, 300, null, null);
    new TransactionTemplate(txm).executeWithoutResult(st -> {
      MtLeverageApprovalHandler h = new MtLeverageApprovalHandler(jdbc, lev, java.time.Clock.systemUTC(), customers);
      Approval a = approvalOf((String) r.get("orderNo"));
      h.onRejected(a, null, "风险评估不通过", h.lockSubject(a));
      jdbc.update("UPDATE approval SET status='REJECTED', result_reason=? WHERE id=?", "风险评估不通过", a.id());
    });
    idle();
    assertThat(portalOrder(login).get("status")).isEqualTo("REJECTED");
    assertThat(portalOrder(login).get("rejectReason")).isEqualTo("风险评估不通过");
    assertThat((String) notices(customerId).get(0).get("body_zh")).contains("风险评估不通过", "1:100");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=?", Integer.class, login)).isEqualTo(100);
    assertThat(new MtLeverageApprovalHandler(jdbc, lev, java.time.Clock.systemUTC(), customers).notifiesOwnResult()).as("通知中心不再另发 E-39").isTrue();
  }

  @Test
  @DisplayName("AC-15-06 update 明确拒绝：单失败、客户站内信大白话（不带错误码）、杠杆仍 1:100；人工标失败写\"客服核对后\"")
  void leverageRefusedNotifies() {
    long login = account(100);
    GW.updateMode.set("REFUSED");
    Map<String, Object> r = lev.apply(customerId, login, 200, null, null);
    idle();
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("REFUSED");
    assertThat(portalOrder(login).get("error")).isEqualTo("MT5_REFUSED/3");
    String body = (String) notices(customerId).get(0).get("body_zh");
    assertThat(body).contains("交易服务器拒绝了这次修改", "1:100").doesNotContain("MT5_REFUSED");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=?", Integer.class, login)).isEqualTo(100);

    GW.updateMode.set("UNKNOWN");
    Map<String, Object> r2 = lev.apply(customerId, login, 500, null, null);
    idle();
    lev.manual((Long) r2.get("orderId"), "REFUSED");
    assertThat((String) notices(customerId).get(1).get("body_zh")).contains("客服核对后确认没有改成");
  }

  @Test
  @DisplayName("AC-15-53 AC-16-03（超档位 1:300）a) 待审、没人领取时客户撤回：单已撤回、审批单已撤回（之后客服领取 409\"单子已撤回\"见 ApprovalCenterTest）、杠杆不变、可以重新提；b) 客服已领取：409 NOT_WITHDRAWABLE\"客服已在处理\"，回应不带员工名")
  void customerWithdraw() {
    long login = account(100);
    Map<String, Object> r = lev.apply(customerId, login, 300, null, null);
    assertThat(portalOrder(login).get("approvalStatus")).isEqualTo("PENDING");
    lev.withdraw(customerId, login, "127.0.0.1");
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r.get("orderId"))).isEqualTo("WITHDRAWN");
    assertThat(approvalOf((String) r.get("orderNo")).status()).isEqualTo("WITHDRAWN");
    assertThat(jdbc.queryForObject("SELECT leverage FROM mt_account WHERE login=?", Integer.class, login)).isEqualTo(100);
    assertThat(GW.params("user/update")).isEmpty();

    Map<String, Object> r2 = lev.apply(customerId, login, 300, null, null);
    jdbc.update("UPDATE approval SET status='CLAIMED', claimed_by_name='客服甲', claimed_at=UTC_TIMESTAMP(3) WHERE type='MT_LEV' AND ref_id=?", r2.get("orderNo"));
    assertThat(portalOrder(login).get("approvalStatus")).isEqualTo("CLAIMED");
    assertThatThrownBy(() -> lev.withdraw(customerId, login, null)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.code()).isEqualTo("NOT_WITHDRAWABLE");
      assertThat(e.getMessage()).contains("客服已在处理").doesNotContain("客服甲");
    });
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE id=?", String.class, r2.get("orderId"))).isEqualTo("PENDING");
  }

  @Test
  @DisplayName("AC-15-53 撤回只认自己的待审单：别人的账号、档内直改的单（不是待审）都 404")
  void withdrawOnlyOwnPending() {
    long login = account(100);
    lev.apply(customerId, login, 200, null, null);
    idle();
    assertThatThrownBy(() -> lev.withdraw(customerId, login, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ORDER_NOT_FOUND"));
    long other = account(100);
    lev.apply(customerId, other, 300, null, null);
    assertThatThrownBy(() -> lev.withdraw(ibCustomerId, other, null))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("ORDER_NOT_FOUND"));
  }
}
