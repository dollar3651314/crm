package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.restore.api.RestoreConversion;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 第 7 批 B7-2：恢复数据待确认（restore.pending）时出金的每个出口都停（R-43-01、R-43-02、R-05-19、N17 ①、S-Q60）。
 * 每条用例都核"假 TopUP 收到 0 次"（{@code TOPUP.requests}）和钱包没动；被拒的核没建单、审计条数不变。
 * 闸门只由 {@code restore_state} 一行决定（服务器命令写），用例自己插、{@link #closeGate} 删掉，不影响别的用例。
 */
class RestoreGateWithdrawDbTest extends WithdrawalPayoutContractSupport {
  @Autowired
  WithdrawalPayoutService svc;
  @Autowired
  List<RestoreConversion> conversions;
  @Autowired
  app.crm.funds.api.FundsHealth health;

  void openGate() {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
  }

  @AfterEach
  void closeGate() {
    jdbc.update("DELETE FROM restore_state");
  }

  @Autowired
  org.springframework.core.env.Environment env;

  /** 启动转换（同 RestoreStartup 的顺序，在一个事务里）；只留下这几位客户的改动，别的用例留下的单改回去（ScopedRestoreConversion） */
  void convert(long... keep) {
    java.util.Map<Long, Object[]> others = ScopedRestoreConversion.snapshotOthers(jdbc, keep);
    tx(() -> {
      ScopedRestoreConversion.convertAll(conversions);
      return null;
    });
    ScopedRestoreConversion.restoreOthers(jdbc, others);
  }

  WithdrawalPayoutOps.View approve(long id) {
    long aid = ops.approvalId(id);
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    return ops.get(id);
  }

  long fundTxCount(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW'", Long.class, customerId);
  }

  long audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
  }

  String status(long id) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id);
  }

  String restoreCheck(long id) {
    return jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id);
  }

  static AdminContext finance() {
    return new AdminContext(1, "财务", "finance@example.test", "sa", Set.of("KH-17", "ZJ-05"), "127.0.0.1", null, false, "ALL");
  }

  @Test
  @DisplayName("B7-2 提交出金：闸门为真 → 409 RESTORE_PENDING，不建单、不冻结、不调 TopUP、审计不变")
  void submitRejected() {
    long c = customer("1000.00");
    openGate();
    int reqBefore = TOPUP.requests.size();
    long auditBefore = audits();
    assertThatThrownBy(() -> ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("RESTORE_PENDING");
        });
    assertThat(fundTxCount(c)).as("没建出金单").isZero();
    assertWallet(c, "1000.00", "0.00");
    assertThat(TOPUP.requests.size()).as("假 TopUP 收到 0 次").isEqualTo(reqBefore);
    assertThat(audits()).as("审计条数不变").isEqualTo(auditBefore);
  }

  @Test
  @DisplayName("B7-2 审批通过：闸门为真 → 待财务确认、不进付款、TopUP 0 次，钱还冻着、钱包核对对得上")
  void approveWhilePending() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    openGate();
    int reqBefore = TOPUP.requests.size();
    WithdrawalPayoutOps.View after = approve(v.id());
    assertThat(after.status()).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(after.payoutNo()).isNull();
    assertThat(TOPUP.requests.size()).as("假 TopUP 收到 0 次").isEqualTo(reqBefore);
    assertThat(topupPayouts(v.txNo())).isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(health.checkCustomer(c).mismatches()).as("待财务确认算还冻着钱").isEmpty();
  }

  @Test
  @DisplayName("B7-2 N17 ①：恢复后标了待核对的出金，闸门已关也只到待财务确认，不发 TopUP")
  void approveRestoreChecked() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
    jdbc.update("UPDATE fund_tx SET restore_check = 'PENDING_CHECK' WHERE id = ?", v.id());
    int reqBefore = TOPUP.requests.size();
    WithdrawalPayoutOps.View after = approve(v.id());
    assertThat(after.status()).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(TOPUP.requests.size()).as("假 TopUP 收到 0 次").isEqualTo(reqBefore);
    assertWallet(c, "1000.00", "100.00");
  }

  @Test
  @DisplayName("B7-2 启动转换：待付款（含挂起）、付款中、不明 → 待财务确认；审批中只打待核对；挂起原因保留")
  void conversion() {
    long c = customer("5000.00");
    long c2 = customer("5000.00"); // 每客户每分钟最多提交 3 笔（限次），分两个客户
    WithdrawalPayoutOps.View paying = paying(c, "100.00");
    TOPUP.loseWithdrawReply = true;
    WithdrawalPayoutOps.View unknown = approve(ops.submit(c, "TRC20", TRON_ADDRESS, m("101.00"), rid()).id());
    TOPUP.loseWithdrawReply = false;
    assertThat(unknown.status()).isEqualTo("PAYOUT_UNKNOWN");
    TOPUP.available = new BigDecimal("1.00");
    WithdrawalPayoutOps.View waiting = approve(ops.submit(c, "TRC20", TRON_ADDRESS, m("102.00"), rid()).id());
    WithdrawalPayoutOps.View suspended = approve(ops.submit(c2, "TRC20", TRON_ADDRESS, m("103.00"), rid()).id());
    TOPUP.available = new BigDecimal("100000");
    assertThat(waiting.status()).isEqualTo("WAIT_PAYMENT");
    assertThat(tx(() -> svc.add(suspended.id(), "RISK", app.crm.common.audit.Audit.Actor.system()))).isTrue();
    WithdrawalPayoutOps.View approving = ops.submit(c2, "TRC20", TRON_ADDRESS, m("104.00"), rid());

    openGate();
    long auditBefore = audits();
    convert(c, c2);
    assertThat(audits()).as("转换写一条汇总审计").isEqualTo(auditBefore + 1);
    java.util.Map<String, Object> a = jdbc.queryForMap("SELECT actor_type, actor_name, category, action, high_risk, JSON_EXTRACT(after_json, '$.withdrawToFinConfirm') AS fin,"
        + " JSON_EXTRACT(after_json, '$.withdrawApprovingMarked') AS appr FROM audit_log ORDER BY id DESC LIMIT 1");
    assertThat(a.get("actor_type")).isEqualTo("SYSTEM");
    assertThat(a.get("actor_name")).isEqualTo("系统·恢复数据");
    assertThat(a.get("action")).isEqualTo("恢复后资金单转换");
    assertThat(String.valueOf(a.get("fin"))).as("这两位客户 4 笔转待财务确认（别的客户的已改回，计数里可能有）").satisfies(v -> assertThat(Integer.parseInt(v)).isGreaterThanOrEqualTo(4));
    assertThat(Integer.parseInt(String.valueOf(a.get("appr")))).isGreaterThanOrEqualTo(1);
    for (WithdrawalPayoutOps.View v : List.of(paying, unknown, waiting, suspended)) {
      assertThat(status(v.id())).as(v.txNo()).isEqualTo("PENDING_FIN_CONFIRM");
    }
    assertThat(status(approving.id())).isEqualTo("PENDING");
    assertThat(restoreCheck(approving.id())).isEqualTo("PENDING_CHECK");
    assertThat(svc.activeReasons(suspended.id())).as("挂起原因保留").containsExactly("RISK");
    assertWallet(c, "5000.00", "303.00");
    assertWallet(c2, "5000.00", "207.00");
    assertThat(health.checkCustomer(c).mismatches()).isEmpty();
    assertThat(health.checkCustomer(c2).mismatches()).isEmpty();
  }

  @Test
  @DisplayName("B7-2 R-43-02：待财务确认的出金收到 TopUP 回调（完成 / 拒绝）→ 只记 RESTORE_HELD，不改状态、不结算、不解冻")
  void callbackHeld() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    openGate();
    convert(c);
    FakeTopUp.Callback done = TOPUP.moveWithdrawal(v.payoutNo(), "completed", "0xb72held", null);
    FakeTopUp.Callback rejected = TOPUP.moveWithdrawal(v.payoutNo(), "rejected", null, "risk");
    int reqBefore = TOPUP.requests.size();
    deliver(done);
    deliver(rejected);
    assertThat(TOPUP.requests.size()).as("回调后不再去 TopUP 查（拒绝也不复查）").isEqualTo(reqBefore);
    assertThat(status(v.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(counting.settlesOf(c)).isZero();
    assertThat(counting.unfreezesOf(c)).isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE fund_tx_id = ? AND handle_result = 'RESTORE_HELD'", Long.class, v.id()))
        .isEqualTo(2);
  }

  @Test
  @DisplayName("B7-2 待付款自动重发：闸门为真（转换前）这一轮跳过，TopUP 0 次")
  void resendSkipped() {
    long c = customer("1000.00");
    TOPUP.available = new BigDecimal("1.00");
    WithdrawalPayoutOps.View v = approve(ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    TOPUP.available = new BigDecimal("100000");
    assertThat(v.status()).isEqualTo("WAIT_PAYMENT");
    openGate();
    int reqBefore = TOPUP.requests.size();
    assertThat(svc.retryWaiting()).isZero();
    assertThat(status(v.id())).isEqualTo("WAIT_PAYMENT");
    assertThat(TOPUP.requests.size()).as("假 TopUP 收到 0 次").isEqualTo(reqBefore);
    // 收尾：闸门关了以后照常重发、付完（不给别的用例留没挂起的待付款单：WithdrawalPayoutErrorsDbTest 按"TopUP 只建 1 笔"核对，
    // 会把留下的这张一起重发；#150 第 3 轮 CI backend 红过一次）
    closeGate();
    assertThat(svc.retryWaiting()).isGreaterThanOrEqualTo(1);
    WithdrawalPayoutOps.View sent = ops.get(v.id());
    assertThat(sent.status()).as("闸门关了照常重发").isEqualTo("PAYING");
    deliver(TOPUP.moveWithdrawal(sent.payoutNo(), "completed", "0xb72resend", null));
    assertThat(status(v.id())).isEqualTo("DONE");
    assertWallet(c, "900.00", "0.00");
  }

  @Test
  @DisplayName("B7-2 付款查询：闸门为真（转换前）这一轮跳过，TopUP 0 次，完成了也不结算")
  void querySkipped() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    TOPUP.moveWithdrawal(v.payoutNo(), "completed", "0xb72query", null);
    openGate();
    int reqBefore = TOPUP.requests.size();
    assertThat(svc.queryRound()).isZero();
    assertThat(status(v.id())).isEqualTo("PAYING");
    assertThat(counting.settlesOf(c)).isZero();
    assertThat(TOPUP.requests.size()).as("假 TopUP 收到 0 次").isEqualTo(reqBefore);
  }

  @Test
  @DisplayName("B7-2 S-Q60：客户撤回待财务确认的出金 → 409，钱还冻着；财务退回钱包 → 409，不解冻、审计不变")
  void cancelAndRefundRejected() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    openGate();
    convert(c);
    long auditBefore = audits();
    assertThatThrownBy(() -> svc.withdrawByCustomer(c, v.id(), "127.0.0.1"))
        .isInstanceOfSatisfying(BizException.class, e -> {
          assertThat(e.status()).isEqualTo(409);
          assertThat(e.code()).isEqualTo("RESTORE_PENDING");
        });
    assertThatThrownBy(() -> svc.refund(v.id(), "核对", "截图", finance()))
        .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.code()).isEqualTo("RESTORE_PENDING"));
    assertThat(status(v.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(counting.unfreezesOf(c)).isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(audits()).as("审计条数不变").isEqualTo(auditBefore);
  }
  @Test
  @DisplayName("B7-2 #150 🟡②：应用启动到转换做完之间（闸门为真、单子还是付款中）收到 TopUP 回调（拒绝 / 失败 / 完成）→ 只记 RESTORE_HELD，不退回钱包、不结算、不复查")
  void callbackBeforeConversion() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    openGate(); // 还没转换：单子仍是 PAYING
    FakeTopUp.Callback rejected = TOPUP.moveWithdrawal(v.payoutNo(), "rejected", null, "risk");
    FakeTopUp.Callback failed = TOPUP.moveWithdrawal(v.payoutNo(), "failed", null, "chain");
    FakeTopUp.Callback done = TOPUP.moveWithdrawal(v.payoutNo(), "completed", "0xb72early", null);
    int reqBefore = TOPUP.requests.size();
    deliver(rejected);
    deliver(failed);
    deliver(done);
    assertThat(TOPUP.requests.size()).as("拒绝也不复查").isEqualTo(reqBefore);
    assertThat(status(v.id())).as("没被改成已退回 / 失败 / 完成").isEqualTo("PAYING");
    assertThat(counting.unfreezesOf(c)).as("没退回钱包").isZero();
    assertThat(counting.settlesOf(c)).as("没结算").isZero();
    assertWallet(c, "1000.00", "100.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM provider_callback WHERE fund_tx_id = ? AND handle_result = 'RESTORE_HELD'", Long.class, v.id()))
        .isEqualTo(3);
    // 查询入口同样不推进
    assertThat(svc.applyPayout(v.id(), "failed", null, "query")).isFalse();
    assertThat(status(v.id())).isEqualTo("PAYING");
  }

  @Test
  @DisplayName("B7-2 #150 🟡②：闸门为真时已终态的单照旧——已退回钱包后再收到『已付款』只记差异（不改单、不动钱），不当成 RESTORE_HELD")
  void terminalUnaffected() {
    long c = customer("1000.00");
    WithdrawalPayoutOps.View v = paying(c, "100.00");
    jdbc.update("UPDATE fund_tx SET status = 'REFUNDED' WHERE id = ?", v.id());
    openGate();
    assertThat(svc.heldForRestore(v.payoutNo())).isFalse();
    jdbc.update("UPDATE fund_tx SET status = 'PAYING' WHERE id = ?", v.id());
    assertThat(svc.heldForRestore(v.payoutNo())).as("没到终态 → 恢复期只记").isTrue();
    jdbc.update("DELETE FROM restore_state");
    assertThat(svc.heldForRestore(v.payoutNo())).as("闸门关了不拦").isFalse();
  }

  @Test
  @DisplayName("B7-2 ⑦ 并发：审批通过 vs 启动转换，两种先后都只有一种结果——待财务确认、TopUP 0 次、钱还冻着（闸门锁住出金单，两个事务都排上再放开）")
  void approveVsConversion() throws Exception {
    for (boolean approveFirst : new boolean[] {true, false}) {
      long c = customer("1000.00");
      WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m("100.00"), rid());
      long aid = ops.approvalId(v.id());
      Reviewer r = reviewer();
      tx(() -> center.claim(r, aid));
      openGate();
      int reqBefore = TOPUP.requests.size();
      java.util.Map<Long, Object[]> others = ScopedRestoreConversion.snapshotOthers(jdbc, c);
      java.util.concurrent.Callable<Object> approve = () -> tx(() -> {
        center.approve(r, aid);
        return null;
      });
      java.util.concurrent.Callable<Object> convert = () -> tx(() -> {
        ScopedRestoreConversion.convertAll(conversions);
        return null;
      });
      java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try (WalletGate gate = WalletGate.fundTx(env, v.id())) {
        List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
        fs.add(pool.submit(approveFirst ? approve : convert));
        gate.await(1, fs);
        fs.add(pool.submit(approveFirst ? convert : approve));
        gate.await(2, fs);
        assertThat(gate.waiting()).as("两个事务都排在出金单的锁上").isEqualTo(2);
        gate.close();
        for (java.util.concurrent.Future<?> f : fs) f.get(30, java.util.concurrent.TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
        ScopedRestoreConversion.restoreOthers(jdbc, others);
      }
      String why = approveFirst ? "审批先" : "转换先";
      assertThat(status(v.id())).as(why).isEqualTo("PENDING_FIN_CONFIRM");
      assertThat(ops.get(v.id()).payoutNo()).as(why).isNull();
      assertThat(TOPUP.requests.size()).as(why + "：假 TopUP 收到 0 次").isEqualTo(reqBefore);
      assertWallet(c, "1000.00", "100.00");
      if (!approveFirst) assertThat(restoreCheck(v.id())).as("转换先：打了待核对").isEqualTo("PENDING_CHECK");
      jdbc.update("DELETE FROM restore_state");
    }
  }

  @Test
  @DisplayName("B7-2 #150 复审 🟡1：转换列完 id 后客户撤回挂起的待付款单 → 逐张 UPDATE 的状态条件挡住，仍是已撤回、钱已解冻、不打待核对")
  void withdrawnAfterListing() throws Exception {
    long c1 = customer("1000.00");
    long c2 = customer("1000.00");
    WithdrawalPayoutOps.View gateRow = paying(c1, "100.00");
    TOPUP.available = new BigDecimal("1.00");
    WithdrawalPayoutOps.View target = approve(ops.submit(c2, "TRC20", TRON_ADDRESS, m("100.00"), rid()).id());
    TOPUP.available = new BigDecimal("100000");
    assertThat(target.status()).isEqualTo("WAIT_PAYMENT");
    assertThat(tx(() -> svc.add(target.id(), "RISK", app.crm.common.audit.Audit.Actor.system()))).isTrue();
    assertThat(gateRow.id()).as("闸门那张排在前面：转换列完 id、改到它时停住").isLessThan(target.id());
    java.util.Map<Long, Object[]> others = ScopedRestoreConversion.snapshotOthers(jdbc, c1, c2);
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(1);
    try (WalletGate gate = WalletGate.fundTx(env, gateRow.id())) {
      List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>();
      fs.add(pool.submit(() -> tx(() -> {
        ScopedRestoreConversion.convertAll(conversions);
        return null;
      })));
      gate.await(1, fs);
      // 转换已经列完 id（停在闸门那张的 UPDATE 上）；这时客户撤回挂起的待付款单（闸门不看 restore_state：
      // 用例里不开恢复闸门，只模拟"列完 id 到改这张之间状态变了"）
      svc.withdrawByCustomer(c2, target.id(), "127.0.0.1");
      assertThat(status(target.id())).isEqualTo("WITHDRAWN");
      gate.close();
      fs.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      ScopedRestoreConversion.restoreOthers(jdbc, others);
    }
    assertThat(status(gateRow.id())).as("闸门那张照常转").isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(status(target.id())).as("撤回的不被改回待财务确认").isEqualTo("WITHDRAWN");
    assertThat(restoreCheck(target.id())).isEqualTo("NONE");
    assertWallet(c2, "1000.00", "0.00");
    assertWallet(c1, "1000.00", "100.00");
    assertThat(health.checkCustomer(c2).mismatches()).isEmpty();
  }
}
