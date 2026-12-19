package app.crm.funds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundTxType;
import app.crm.funds.api.NewFundTx;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** B3-2：资金单建单、request_id 防重复（真并发）、按类型的状态机、审计同事务。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-fundtx")
@ActiveProfiles("test")
class FundTxDbTest {
  @Autowired
  FundTxService service;
  @Autowired
  Customers customers;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager txm;

  static final Audit.Actor ACTOR = new Audit.Actor(Audit.ActorType.CUSTOMER, 1L, "客户");

  private long customer() {
    String email = "fund-" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "资金单客户",
        null, null, "自然流量", null, "127.0.0.1", LocalDateTime.of(2026, 12, 16, 2, 0)));
  }

  private NewFundTx deposit(long customerId, String requestId, String amount) {
    return NewFundTx.of(FundTxType.DEPOSIT).customer(customerId).amount(new BigDecimal(amount))
        .request("CUSTOMER", customerId, requestId).actor(ACTOR);
  }

  private NewFundTx transfer(long customerId, String requestId, String amount) {
    return NewFundTx.of(FundTxType.WALLET_TO_MT5).customer(customerId).login(80000001L)
        .amount(new BigDecimal(amount)).walletKind("MAIN").request("CUSTOMER", customerId, requestId).actor(ACTOR);
  }

  @Test
  @DisplayName("建入金单：单号 DEP-服务器日-序号，状态已到账，同一事务写创建审计")
  void createDeposit() {
    long c = customer();
    FundTx tx = service.create(deposit(c, "req-" + UUID.randomUUID(), "100.00"));
    assertThat(tx.txNo()).matches("DEP-\\d{6}-\\d{6,}");
    assertThat(tx.status()).isEqualTo(FundTxStatus.RECEIVED);
    assertThat(tx.serverDay()).isNotNull();
    assertThat(tx.amount()).isEqualByComparingTo("100.00");
    List<Map<String, Object>> audits = jdbc.queryForList(
        "SELECT action, after_json, reason FROM audit_log WHERE object_type='fund_tx' AND object_id=? ORDER BY id",
        String.valueOf(tx.id()));
    assertThat(audits).hasSize(1);
    assertThat(audits.get(0).get("action")).isEqualTo("创建资金单");
    assertThat(String.valueOf(audits.get(0).get("after_json"))).contains("RECEIVED").contains(tx.txNo());
  }

  @Test
  @DisplayName("外层事务里重复提交：撞唯一键只回滚建单那层，外层事务不被标成只能回滚，返回第一次那张、外层后续写入照常提交")
  void duplicateInsideOuterTransaction() {
    long c = customer();
    String req = "outer-" + UUID.randomUUID();
    NewFundTx cmd = deposit(c, req, "50.00");
    FundTx first = service.create(cmd);
    FundTx again = new TransactionTemplate(txm).execute(s -> {
      FundTx r = service.create(cmd);
      jdbc.update("UPDATE customer SET name='外层仍在' WHERE id=?", c);
      return r;
    });
    assertThat(again.id()).as("返回第一次那张").isEqualTo(first.id());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id=? AND request_id=?", Integer.class, c, req))
        .as("只有 1 张单").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT name FROM customer WHERE id=?", String.class, c))
        .as("外层事务没被标成只能回滚，后续写入提交了").isEqualTo("外层仍在");
  }

  @Test
  @DisplayName("同一提交人同一请求编号并发 8 线程 × 5 轮：只有 1 张单、8 次拿到同一个单号")
  void sameRequestConcurrentOnlyOne() throws Exception {
    long c = customer();
    ExecutorService ex = Executors.newFixedThreadPool(8);
    try {
      for (int round = 1; round <= 5; round++) {
        String req = "same-" + UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<FundTx>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          fs.add(ex.submit(() -> {
            start.await();
            return service.create(deposit(c, req, "10.00"));
          }));
        }
        start.countDown();
        List<Long> ids = new ArrayList<>();
        for (Future<FundTx> f : fs) ids.add(f.get(60, TimeUnit.SECONDS).id());
        assertThat(ids).as("第 " + round + " 轮").containsOnly(ids.get(0));
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE submitter_kind='CUSTOMER' AND submitter_id=? AND request_id=?",
            Integer.class, c, req);
        assertThat(rows).as("第 " + round + " 轮").isEqualTo(1);
      }
    } finally {
      ex.shutdownNow();
    }
  }

  @Test
  @DisplayName("不同提交人用同一个请求编号：各建各的，互不影响")
  void differentSubmittersSameRequestAreIndependent() {
    long a = customer();
    long b = customer();
    String req = "shared-" + UUID.randomUUID();
    FundTx ta = service.create(deposit(a, req, "10.00"));
    FundTx tb = service.create(deposit(b, req, "10.00"));
    assertThat(ta.id()).isNotEqualTo(tb.id());
    assertThat(service.byRequest("CUSTOMER", a, req).id()).isEqualTo(ta.id());
    assertThat(service.byRequest("CUSTOMER", b, req).id()).isEqualTo(tb.id());
  }

  @Test
  @DisplayName("同一请求编号内容不一致：409 REQUEST_ID_USED「请求编号已用过」，不建第二张")
  void sameRequestDifferentContentRejected() {
    long c = customer();
    String req = "diff-" + UUID.randomUUID();
    FundTx first = service.create(deposit(c, req, "10.00"));
    assertThatThrownBy(() -> service.create(deposit(c, req, "20.00")))
        .isInstanceOf(BizException.class)
        .hasMessageContaining("请求编号已用过")
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.REQUEST_ID_USED);
    Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE submitter_kind='CUSTOMER' AND submitter_id=? AND request_id=?",
        Integer.class, c, req);
    assertThat(rows).isEqualTo(1);
    assertThat(service.byRequest("CUSTOMER", c, req).id()).isEqualTo(first.id());
  }

  @Test
  @DisplayName("同一请求编号内容一致：原样返回第一次的结果，不报错、不建第二张")
  void sameRequestSameContentReturnsFirst() {
    long c = customer();
    String req = "same-content-" + UUID.randomUUID();
    FundTx first = service.create(deposit(c, req, "10.00"));
    FundTx again = service.create(deposit(c, req, "10.00"));
    assertThat(again.id()).isEqualTo(first.id());
    assertThat(again.txNo()).isEqualTo(first.txNo());
  }

  @Test
  @DisplayName("状态机：处理中→状态不明→待人工→完成；状态不明不能直接到失败；失败·单号作废能改判完成")
  void transferStateMachine() {
    long c = customer();
    FundTx a = service.create(transfer(c, "st-a-" + UUID.randomUUID(), "10.00"));
    assertThat(a.status()).isEqualTo(FundTxStatus.PENDING);
    assertThat(service.transition(a.id(), FundTxStatus.PROCESSING, Audit.Actor.system(), "发给 MT5").status())
        .isEqualTo(FundTxStatus.PROCESSING);
    assertThat(service.transition(a.id(), FundTxStatus.UNKNOWN, Audit.Actor.system(), "MT5 超时").status())
        .isEqualTo(FundTxStatus.UNKNOWN);
    assertThatThrownBy(() -> service.transition(a.id(), FundTxStatus.FAILED, Audit.Actor.system(), "直接失败"))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.TRANSITION_INVALID);
    assertThat(service.transition(a.id(), FundTxStatus.MANUAL, Audit.Actor.system(), "查不清").status())
        .isEqualTo(FundTxStatus.MANUAL);
    assertThat(service.transition(a.id(), FundTxStatus.DONE, Audit.Actor.system(), "人工确认").status())
        .isEqualTo(FundTxStatus.DONE);

    FundTx b = service.create(transfer(c, "st-b-" + UUID.randomUUID(), "10.00"));
    assertThat(service.transition(b.id(), FundTxStatus.PROCESSING, Audit.Actor.system(), "发给 MT5").status())
        .isEqualTo(FundTxStatus.PROCESSING);
    assertThat(service.transition(b.id(), FundTxStatus.FAILED_VOID, Audit.Actor.system(), "MT5 拒绝").status())
        .isEqualTo(FundTxStatus.FAILED_VOID);
    assertThat(service.transition(b.id(), FundTxStatus.DONE, Audit.Actor.system(), "补单成功").status())
        .isEqualTo(FundTxStatus.DONE);
  }

  @Test
  @DisplayName("状态机：互转父单只能从处理中到完成 / 部分完成 / 部分完成·已归还欠款 / 失败")
  void parentStateMachine() {
    long c = customer();
    FundTx p = service.create(NewFundTx.of(FundTxType.TRANSFER_PARENT).customer(c).amount(new BigDecimal("10.00"))
        .request("CUSTOMER", c, "parent-" + UUID.randomUUID()).actor(ACTOR));
    assertThat(service.transition(p.id(), FundTxStatus.PARTIAL_DEBT_REPAID, Audit.Actor.system(), "第一段还了欠款").status())
        .isEqualTo(FundTxStatus.PARTIAL_DEBT_REPAID);
    assertThatThrownBy(() -> service.transition(p.id(), FundTxStatus.DONE, Audit.Actor.system(), "不能再改"))
        .isInstanceOf(BizException.class);
  }

  @Test
  @DisplayName("入金单只有已到账，不能迁移")
  void depositHasNoTransition() {
    long c = customer();
    FundTx tx = service.create(deposit(c, "dep-st-" + UUID.randomUUID(), "10.00"));
    assertThatThrownBy(() -> service.transition(tx.id(), FundTxStatus.PROCESSING, Audit.Actor.system(), "x"))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.TRANSITION_INVALID);
  }

  @Test
  @DisplayName("每次状态变化同一事务写审计（前、后状态、原因）")
  void transitionWritesAudit() {
    long c = customer();
    FundTx tx = service.create(transfer(c, "au-" + UUID.randomUUID(), "10.00"));
    service.transition(tx.id(), FundTxStatus.PROCESSING, Audit.Actor.system(), "发给 MT5");
    service.transition(tx.id(), FundTxStatus.FAILED, Audit.Actor.system(), "MT5 明确拒绝");
    List<Map<String, Object>> rows = jdbc.queryForList(
        "SELECT action, before_json, after_json, reason FROM audit_log WHERE object_type='fund_tx' AND object_id=? ORDER BY id",
        String.valueOf(tx.id()));
    assertThat(rows).hasSize(3);
    Map<String, Object> change = rows.get(2);
    assertThat(change.get("action")).isEqualTo("资金单状态变更");
    assertThat(String.valueOf(change.get("before_json"))).contains("PROCESSING");
    assertThat(String.valueOf(change.get("after_json"))).contains("FAILED");
    assertThat(change.get("reason")).isEqualTo("MT5 明确拒绝");
  }

  @Test
  @DisplayName("调用方回滚：状态变化和审计一起回滚")
  void transitionRollsBackWithCaller() {
    long c = customer();
    FundTx tx = service.create(transfer(c, "rb-" + UUID.randomUUID(), "10.00"));
    Integer before = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?",
        Integer.class, String.valueOf(tx.id()));
    assertThatThrownBy(() -> new TransactionTemplate(txm).executeWithoutResult(s -> {
      service.transition(tx.id(), FundTxStatus.FAILED, Audit.Actor.system(), "会被回滚");
      throw new IllegalStateException("boom");
    })).isInstanceOf(IllegalStateException.class);
    assertThat(service.byId(tx.id()).status()).isEqualTo(FundTxStatus.PENDING);
    Integer after = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type='fund_tx' AND object_id=?",
        Integer.class, String.valueOf(tx.id()));
    assertThat(after).isEqualTo(before);
  }

  @Test
  @DisplayName("本批未实现的类型、缺客户、金额不合法、请求编号缺提交人都拒绝")
  void invalidCreate() {
    long c = customer();
    assertThatThrownBy(() -> service.create(NewFundTx.of(FundTxType.WITHDRAW).customer(c).amount(new BigDecimal("10.00"))))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.TYPE_NOT_SUPPORTED);    assertThatThrownBy(() -> service.create(NewFundTx.of(FundTxType.ADJUSTMENT).customer(c).amount(new BigDecimal("10.00"))))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.TYPE_NOT_SUPPORTED);
    assertThatThrownBy(() -> service.create(NewFundTx.of(FundTxType.DEPOSIT).amount(new BigDecimal("10.00"))))
        .isInstanceOf(BizException.class);
    assertThatThrownBy(() -> service.create(NewFundTx.of(FundTxType.DEPOSIT).customer(c).amount(new BigDecimal("0.001"))))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.AMOUNT_INVALID);
    assertThatThrownBy(() -> service.create(NewFundTx.of(FundTxType.DEPOSIT).customer(c).amount(new BigDecimal("10.00"))
        .request(null, c, "no-submitter-" + UUID.randomUUID())))
        .isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo(FundTxService.REQUEST_INVALID);
  }
}
