package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.transfer.TransferService;
import app.crm.funds.withdraw.RestoreCheckService;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.restore.api.RestoreConfirmOps;
import app.crm.restore.api.RestoreResume;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 7 批 B7-4：{@code crm restore-confirm} 的预览 / 确认（R-43-04、AC-43-05）和确认后按顺序执行（R-43-05～07、AC-43-10、AC-43-12、AC-05-74、AC-05-75 a）。
 * 假 TopUP（真 HTTP）+ 假 MT5（{@link ContractMt5Fake}）；不连真实外部。
 * <p>执行任务和清单都是全表的：每个用例开头把别的用例留下的待确认类单子（待财务确认、已通过·等执行、标了待核对）挪开（status / restore_check 改成 PARKED），
 * 结束改回；本用例造的、没到终态的单结束时收尾成终态（问题索引"用例留下没挂起的待付款单"）。
 */
@SpringBootTest(properties = {
    "crm.withdraw.payout-query-ms=3600000", "crm.withdraw.payout-query-initial-delay-ms=3600000",
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b74-restore-confirm"})
@ActiveProfiles("test")
@Import({WithdrawalPayoutContractSupport.Config.class, RestoreConfirmDbTest.Mt5Config.class})
class RestoreConfirmDbTest extends WithdrawalPayoutContractSupport {
  private static final AtomicLong LOGINS = new AtomicLong(91_000_000L + Math.floorMod(System.nanoTime(), 5_000_000L));

  @TestConfiguration
  static class Mt5Config {
    @Bean
    @Primary
    ContractMt5Fake contractMt5Fake(Clock clock) {
      return new ContractMt5Fake(clock);
    }

    @Bean
    StuckAdjust stuckAdjust() {
      return new StuckAdjust();
    }
  }

  /** 只在用例里：排在调账组里（order 15 &lt; BARRIER）、打开时有一张"这一轮没做成"（RETRY）的单，看后面的组这一轮停不停 */
  static class StuckAdjust implements RestoreResume {
    volatile boolean on;

    public int order() {
      return 15;
    }

    public String group() {
      return "TEST_STUCK";
    }

    public String label() {
      return "用例：卡住的调账";
    }

    public List<Item> waiting() {
      return on ? List.of(new Item(-1, "TEST-STUCK", java.math.BigDecimal.ONE)) : List.of();
    }

    public Result run(long id) {
      throw new IllegalStateException("用例：这一轮没做成");
    }
  }

  @Autowired
  StuckAdjust stuck;

  @Autowired
  RestoreConfirmOps confirm;
  @Autowired
  RestoreCheckService checks;
  @Autowired
  WithdrawalPayoutService payouts;
  @Autowired
  AdjustmentOps adjustments;
  @Autowired
  TransferService transfers;
  @Autowired
  FundTxService funds;
  @Autowired
  ContractMt5Fake mt5;
  @Autowired
  Clock clock;
  @Autowired
  Environment env;
  @Autowired
  List<app.crm.home.api.TodoSource> todoSources;

  final List<Long> mine = new ArrayList<>();
  Map<Long, String[]> parked = new HashMap<>();

  static final Map<String, String> ID = Map.of("path", "ssh-key", "loginUser", "amos");

  @BeforeEach
  void park() {
    jdbc.update("DELETE FROM restore_state");
    parked = new HashMap<>();
    jdbc.query("SELECT id, status, restore_check FROM fund_tx WHERE status IN ('PENDING_FIN_CONFIRM','APPROVED_WAITING') OR restore_check='PENDING_CHECK'",
        rs -> {
          parked.put(rs.getLong(1), new String[] {rs.getString(2), rs.getString(3)});
        });
    for (Long id : parked.keySet()) jdbc.update("UPDATE fund_tx SET status='PARKED', restore_check='PARKED' WHERE id=?", id);
    mt5.failFind = false;
    jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES ('UNK', ?, UTC_TIMESTAMP(3))", UNK_TO);
  }

  /** B7-4 ②：提醒邮箱"资金单状态不明"那一类的收件人（每个用例加、用完删） */
  static final String UNK_TO = "restore-unk-" + java.util.UUID.randomUUID().toString().substring(0, 8) + "@example.test";

  @AfterEach
  void unpark() {
    jdbc.update("DELETE FROM alert_recipient WHERE email = ?", UNK_TO);
    stuck.on = false;
    mt5.failFind = false;
    mt5.crashOnSend = false;
    jdbc.update("DELETE FROM restore_state");
    for (Long c : mine) {
      // 本用例的单收尾成终态（不留给别的用例的全局重发 / 定时任务捡）
      jdbc.update("UPDATE fund_tx SET status='DONE', restore_check='NONE' WHERE customer_id=? AND status IN"
          + " ('PENDING','PAYING','WAIT_PAYMENT','PAYOUT_UNKNOWN','PENDING_FIN_CONFIRM','APPROVED_WAITING','PROCESSING','UNKNOWN','MANUAL')", c);
    }
    for (var e : parked.entrySet()) jdbc.update("UPDATE fund_tx SET status=?, restore_check=? WHERE id=?", e.getValue()[0], e.getValue()[1], e.getKey());
  }

  // ------------------------------------------------------------------ 造数

  long cust(String main) {
    long c = customer(main);
    mine.add(c);
    return c;
  }

  void openGate(int hoursAgo) {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)",
        Timestamp.valueOf(now().minusHours(hoursAgo)), Timestamp.valueOf(now().minusHours(hoursAgo + 1)));
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  boolean pending() {
    return jdbc.queryForObject("SELECT pending FROM restore_state WHERE id=1", Boolean.class);
  }

  Reviewer staff(String name, String... perms) {
    String email = "b74-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name, "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    Set<String> p = new java.util.HashSet<>(Set.of(perms));
    p.add(Reviewer.VIEW_PERM);
    return new Reviewer(id, name, email, false, p, null, "127.0.0.1");
  }

  AdminContext finance() {
    Reviewer r = staff("恢复核对财务");
    return new AdminContext(r.staffId(), r.name(), r.emailLc(), "fin", Set.of("ZJ-06", "ZJ-07"), "127.0.0.1", "x", false, "ALL");
  }

  /** 发起、闸门为真时审批通过 → 已通过·等执行（调用前要先 openGate） */
  long waitingAdjustment(long c, String direction, String amount, String source) {
    Reviewer f1 = staff("调账 F1");
    Reviewer f2 = staff("调账 F2", "ZJ-08");
    AdminContext ctx = new AdminContext(f1.staffId(), f1.name(), f1.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
    Boolean was = jdbc.queryForObject("SELECT pending FROM restore_state WHERE id=1", Boolean.class);
    jdbc.update("UPDATE restore_state SET pending=0 WHERE id=1"); // 发起在恢复前，审批在恢复期间
    long id = adjustments.createForCustomer(ctx, c, direction, m(amount), source, null, "恢复期调账");
    jdbc.update("UPDATE restore_state SET pending=? WHERE id=1", Boolean.TRUE.equals(was) ? 1 : 0);
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(id));
    tx(() -> {
      center.claim(f2, aid);
      center.approve(f2, aid);
      return null;
    });
    assertThat(status(id)).isEqualTo("APPROVED_WAITING");
    return id;
  }

  /** 恢复时待发的钱包 → MT5 划转：提交时 MT5 没执行、回包丢了（状态不明），再改成恢复后转换的样子（待发、待核对） */
  FundTx pendingTransfer(long c, long login, String amount, boolean executedInMt5) {
    mt5.next(login, executedInMt5 ? ContractMt5Fake.Mode.UNKNOWN_EXECUTED : ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    FundTx f = transfers.walletToMt5(c, login, m(amount), "b74-" + UUID.randomUUID());
    mt5.next(login, ContractMt5Fake.Mode.DONE);
    if (executedInMt5) mt5.reveal(login);
    jdbc.update("UPDATE fund_tx SET status='PENDING', restore_check='PENDING_CHECK', sent_at_utc=NULL WHERE id=?", f.id());
    return funds.byId(f.id());
  }

  long account(long customerId, String balance) {
    long login = LOGINS.getAndIncrement();
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at)"
        + " VALUES (?, ?, 'real\\\\standard', 100, ?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", login, customerId, m(balance));
    mt5.open(login, balance, balance);
    return login;
  }

  /** 闸门为真时提交并审批通过 → 待财务确认（TopUP 没收到） */
  WithdrawalPayoutOps.View finConfirm(long c, String amount) {
    jdbc.update("UPDATE restore_state SET pending=0 WHERE id=1"); // 提交在恢复前（闸门为真时提交被拒）
    WithdrawalPayoutOps.View v = ops.submit(c, "TRC20", TRON_ADDRESS, m(amount), rid());
    jdbc.update("UPDATE restore_state SET pending=1 WHERE id=1");
    long aid = ops.approvalId(v.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    assertThat(status(v.id())).isEqualTo("PENDING_FIN_CONFIRM");
    return v;
  }

  String status(long id) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id=?", String.class, id);
  }

  String txNo(long id) {
    return jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id=?", String.class, id);
  }

  String wallClock() {
    return app.crm.common.time.ServerTime.toWall(clock.instant()).toString().substring(0, 16);
  }

  long confirmLogs(String result) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM restore_confirm_log WHERE result=?", Long.class, result);
  }

  /** 这几张单第一次被改状态的审计 id（看执行顺序） */
  long firstChangeAfter(long fundTxId, long afterAuditId) {
    Long id = jdbc.queryForObject("SELECT MIN(id) FROM audit_log WHERE object_type='fund_tx' AND object_id=? AND id>?", Long.class, String.valueOf(fundTxId), afterAuditId);
    return id == null ? Long.MAX_VALUE : id;
  }

  long maxAudit() {
    Long id = jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM audit_log", Long.class);
    return id;
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> group(Map<String, Object> view, String group) {
    for (Object o : (List<Object>) view.get("groups")) {
      Map<String, Object> g = (Map<String, Object>) o;
      if (group.equals(g.get("group"))) return g;
    }
    throw new AssertionError("没有这一组 " + group);
  }

  @SuppressWarnings("unchecked")
  static List<String> nos(Map<String, Object> view, String group) {
    for (Object o : (List<Object>) view.get("groups")) {
      Map<String, Object> g = (Map<String, Object>) o;
      if (group.equals(g.get("group"))) return (List<String>) g.get("nos");
    }
    throw new AssertionError("没有这一组 " + group);
  }

  // ------------------------------------------------------------------ 主流程

  @Test
  @DisplayName("B7-4 主流程（AC-43-05、AC-05-75 a）：没核完 → 拒绝列单号；核完 → 清单列 J1、T1、W2（3 笔）；先输 2 → 什么都不变；pending 时执行任务一张不碰（TopUP / MT5 0 次）；"
      + "输 3 → pending 清、审计；执行顺序 J1 → T1 → W2，TopUP 收到 W2 一次、W1 0 次，MT5 收到 T1 一次")
  void mainFlow() {
    long c = cust("1000.00");
    long login = account(c, "0.00");
    FundTx t1 = pendingTransfer(c, login, "20.00", false);
    openGate(25);
    long j1 = waitingAdjustment(c, AdjustmentOps.ADD, "10.00", AdjustmentOps.NORMAL);
    WithdrawalPayoutOps.View w1 = finConfirm(c, "100.00");
    WithdrawalPayoutOps.View w2 = finConfirm(c, "80.00");
    AdminContext fin = finance();
    int topupBefore = TOPUP.requests.size();
    int mt5Before = mt5.sendsTo(login).size();

    // ① 没核完：拒绝并列单号，pending 不动，记一行 BLOCKED
    long blockedBefore = confirmLogs("BLOCKED");
    assertThatThrownBy(() -> confirm.preview("Amos", "服务器命令·Amos", ID)).isInstanceOfSatisfying(BizException.class, e -> {
      assertThat(e.status()).isEqualTo(409);
      assertThat(e.code()).isEqualTo("RESTORE_BLOCKED");
      assertThat(e.getMessage()).contains(w1.txNo(), w2.txNo(), txNo(j1), t1.txNo());
    });
    assertThat(confirmLogs("BLOCKED")).isEqualTo(blockedBefore + 1);
    assertThat(pending()).isTrue();

    // ② 财务核对：W1 已付、W2 查不到满 24 小时 → 再发；J1、T1 标已核对
    checks.verdict(w1.id(), RestoreCheckService.PAID, "TopUP W1-001", wallClock(), "0xw1hash", null, fin);
    checks.verdict(w2.id(), RestoreCheckService.RESEND, "TopUP 查无此单截图", wallClock(), null, null, fin);
    checks.markChecked(j1, "看了调账单", fin);
    checks.markChecked(t1.id(), "看了 MT5 记录", fin);
    assertThat(checks.unfinished()).isEmpty();

    // ③ 预览：J1、T1、W2，合计 3
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    assertThat(nos(pre, RestoreResume.ORPHAN_ADJUST)).isEmpty();
    assertThat(nos(pre, RestoreResume.ADJUST)).containsExactly(txNo(j1));
    assertThat(nos(pre, RestoreResume.TRANSFER)).containsExactly(t1.txNo());
    assertThat(nos(pre, RestoreResume.COMMISSION)).isEmpty();
    assertThat(nos(pre, RestoreResume.PAYOUT)).containsExactly(w2.txNo());
    assertThat(pre.get("totalCount")).isEqualTo(3);
    assertThat(pre.get("totalAmount")).isEqualTo("110.00");
    String digest = (String) pre.get("digest");

    // ④ pending 为真时执行任务拿不到租约，一张都不碰
    assertThat(confirm.resumeRound()).isEmpty();
    assertThat(TOPUP.requests.size()).as("确认前 TopUP 0 次").isEqualTo(topupBefore);
    assertThat(mt5.sendsTo(login)).as("确认前 MT5 0 次").hasSize(mt5Before);

    // ⑤ 输错 → 什么都不变
    assertThatThrownBy(() -> confirm.confirm("Amos", "服务器命令·Amos", ID, digest, 2)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("RESTORE_COUNT_MISMATCH"));
    assertThat(pending()).isTrue();
    assertThat(jdbc.queryForObject("SELECT input_count FROM restore_confirm_log ORDER BY id DESC LIMIT 1", Integer.class)).isEqualTo(2);
    assertThat(confirm.resumeRound()).isEmpty();
    assertThat(status(j1)).isEqualTo("APPROVED_WAITING");
    assertThat(TOPUP.requests.size()).isEqualTo(topupBefore);

    // ⑥ 输对 → pending 清、confirmed_at、审计（高危、经办人服务器命令）
    long auditMark = maxAudit();
    confirm.confirm("Amos", "服务器命令·Amos", ID, digest, 3);
    assertThat(pending()).isFalse();
    assertThat(jdbc.queryForObject("SELECT confirmed_at_utc IS NOT NULL FROM restore_state WHERE id=1", Boolean.class)).isTrue();
    Map<String, Object> a = jdbc.queryForMap("SELECT actor_type, actor_name, high_risk, JSON_EXTRACT(after_json, '$.totalCount') AS n FROM audit_log"
        + " WHERE action='恢复数据确认' ORDER BY id DESC LIMIT 1");
    assertThat(a.get("actor_type")).isEqualTo("SERVER_CMD");
    assertThat(a.get("actor_name")).isEqualTo("服务器命令·Amos");
    assertThat(String.valueOf(a.get("n"))).isEqualTo("3");

    // ⑦ 执行一轮：顺序 J1 → T1 → W2
    Map<String, Map<RestoreResume.Result, Integer>> r = confirm.resumeRound();
    assertThat(r.get(RestoreResume.ADJUST)).containsEntry(RestoreResume.Result.DONE, 1);
    assertThat(r.get(RestoreResume.TRANSFER)).containsEntry(RestoreResume.Result.SENT, 1);
    assertThat(r.get(RestoreResume.PAYOUT)).containsEntry(RestoreResume.Result.SENT, 1);
    long sj = firstChangeAfter(j1, auditMark), st = firstChangeAfter(t1.id(), auditMark), sw = firstChangeAfter(w2.id(), auditMark);
    assertThat(sj).as("J1 先于 T1").isLessThan(st);
    assertThat(st).as("T1 先于 W2").isLessThan(sw);
    assertThat(status(j1)).isEqualTo("DONE");
    assertThat(status(t1.id())).isEqualTo("DONE");
    assertThat(mt5.sendsTo(login)).as("MT5 收到 T1 一次").hasSize(mt5Before + 1);
    assertThat(topupPayouts(w2.txNo())).as("TopUP 收到 W2 一次").isEqualTo(1);
    assertThat(topupPayouts(w1.txNo())).as("W1 0 次").isZero();
    assertThat(status(w2.id())).isEqualTo("PAYING");
    assertThat(jdbc.queryForList("SELECT restore_check FROM fund_tx WHERE id IN (?, ?)", String.class, w2.id(), t1.id())).as("发完清标记（#157 复审 ①）")
        .containsOnly("NONE");
    // 清单笔数 = 实际执行笔数
    int executed = r.values().stream().mapToInt(m -> m.getOrDefault(RestoreResume.Result.DONE, 0) + m.getOrDefault(RestoreResume.Result.SENT, 0)).sum();
    assertThat(executed).as("清单 3 笔 = 执行 3 笔").isEqualTo(3);
    // 再跑一轮什么都不做（不重复发）
    assertThat(confirm.resumeRound()).isEmpty();
    assertThat(topupPayouts(w2.txNo())).isEqualTo(1);
    assertThat(mt5.sendsTo(login)).hasSize(mt5Before + 1);
    // 钱包：初始 1000 + J1 10 − T1 20（结算）− W1 100（已付、结算）= 890；W2 80 还冻着（付款中）
    assertWallet(c, "890.00", "80.00");
  }

  @Test
  @DisplayName("B7-4 R-43-07：普通减钱调账可用不够 → 执行失败·可用不足、不动钱；不挡后面的组（出金照发）")
  void insufficientFails() {
    long c = cust("150.00");
    openGate(25);
    long j = waitingAdjustment(c, AdjustmentOps.SUBTRACT, "100.00", AdjustmentOps.NORMAL);
    tx(() -> wallet.debit(c, MAIN, m("100.00"), null)); // 等执行期间可用变少（只剩 50）
    long c2 = cust("200.00");
    WithdrawalPayoutOps.View w = finConfirm(c2, "30.00");
    AdminContext fin = finance();
    checks.markChecked(j, "看了", fin);
    checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, fin);
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), (Integer) pre.get("totalCount"));
    int ledgerBefore = ledgerKinds(c).size();
    Map<String, Map<RestoreResume.Result, Integer>> r = confirm.resumeRound();
    assertThat(r.get(RestoreResume.ADJUST)).containsEntry(RestoreResume.Result.FAILED, 1);
    assertThat(status(j)).isEqualTo("EXEC_FAILED");
    assertWallet(c, "50.00", "0.00");
    assertThat(ledgerKinds(c)).as("没有新流水").hasSize(ledgerBefore);
    assertThat(topupPayouts(w.txNo())).isEqualTo(1);
    // B7-4 ②（crm-batch-b#5）：回财务——首页待办（有 ZJ-07 才有，点进去按执行失败筛好）+ 高级提醒 1 封（提醒邮箱"资金单状态不明"那一类）
    String txNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, j);
    app.crm.home.api.TodoSource todo = todoSources.stream().filter(x -> "ADJUSTMENT_EXEC_FAILED".equals(x.source())).findFirst().orElseThrow();
    long failed = todoCount(todo, fin);
    assertThat(failed).as("至少有刚才这张").isPositive();
    assertThat(todo.items(fin)).singleElement().satisfies(i -> {
      assertThat(i.titleZh()).isEqualTo(failed + " 张调账执行失败·可用不足（补发同金额调账后自动消失；不补发的要人工核）");
      assertThat(i.link()).isEqualTo("/funds?tab=adjust&status=EXEC_FAILED");
    });
    // #346 审查 crm-review#76 🟡1：补发了同客户、同钱包、同方向、同金额的调账（之后的、没驳回）→ 这张不再数；补发的那张被驳回 → 又数回来
    String reNo = "ADJ-RE-" + System.nanoTime();
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, adj_direction, adj_source, server_day, created_at, updated_at)"
        + " VALUES (?, 'ADJUSTMENT', 'PENDING', ?, 100.00, 'MAIN', ?, 'NORMAL', CURRENT_DATE, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", reNo, c, AdjustmentOps.SUBTRACT);
    try {
      assertThat(todoCount(todo, fin)).as("已补发，不再数").isEqualTo(failed - 1);
      jdbc.update("UPDATE fund_tx SET amount = 99.00 WHERE tx_no = ?", reNo);
      assertThat(todoCount(todo, fin)).as("金额不同不算补发").isEqualTo(failed);
      jdbc.update("UPDATE fund_tx SET amount = 100.00, adj_direction = ? WHERE tx_no = ?", AdjustmentOps.ADD, reNo);
      assertThat(todoCount(todo, fin)).as("方向不同不算补发").isEqualTo(failed);
      jdbc.update("UPDATE fund_tx SET adj_direction = ?, status = 'REJECTED' WHERE tx_no = ?", AdjustmentOps.SUBTRACT, reNo);
      assertThat(todoCount(todo, fin)).as("补发的被驳回，又数回来").isEqualTo(failed);
    } finally {
      try (java.sql.Connection mc = app.crm.arch.TestRows.connectMigrate();
          java.sql.PreparedStatement ps = mc.prepareStatement("DELETE FROM fund_tx WHERE tx_no = ?")) {
        ps.setString(1, reNo);
        ps.executeUpdate();
      } catch (java.sql.SQLException e) {
        throw new IllegalStateException(e);
      }
    }
    AdminContext noAdjust = new AdminContext(fin.staffId(), fin.name(), fin.email(), "fin", Set.of("ZJ-06"), "127.0.0.1", "x", false, "ALL");
    assertThat(todo.items(noAdjust)).as("没有 ZJ-07 不给").isEmpty();
    assertThat(jdbc.queryForList("SELECT subject FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", String.class, UNK_TO, "%" + txNo + "%"))
        .singleElement().satisfies(sub -> assertThat(sub).contains("高级").contains("调账执行失败·可用不足"));
    assertThat(confirm.resumeRound().get(RestoreResume.ADJUST)).as("执行失败的不再执行").isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ? AND subject LIKE ?", Integer.class, UNK_TO, "%" + txNo + "%"))
        .as("不重发").isEqualTo(1);
  }

  @Test
  @DisplayName("B7-4 顺序：调账组这一轮还有没做成的（出错 = 下一轮再来）→ 后面的划转、出金这一轮都不做；调账做完后下一轮才发")
  void adjustmentsFirstBarrier() {
    long c = cust("300.00");
    openGate(25);
    WithdrawalPayoutOps.View w = finConfirm(c, "30.00");
    checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, finance());
    stuck.on = true;
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), (Integer) pre.get("totalCount"));
    Map<String, Map<RestoreResume.Result, Integer>> r = confirm.resumeRound();
    assertThat(r.get("TEST_STUCK")).containsEntry(RestoreResume.Result.RETRY, 1);
    assertThat(r).doesNotContainKey(RestoreResume.PAYOUT);
    assertThat(topupPayouts(w.txNo())).as("调账没做完，出金这一轮不发").isZero();
    stuck.on = false;
    assertThat(confirm.resumeRound().get(RestoreResume.PAYOUT)).containsEntry(RestoreResume.Result.SENT, 1);
    assertThat(topupPayouts(w.txNo())).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-4 AC-43-10：MT5 已有 CRM#T8 → 按已完成、不再发、余额不再加")
  void transferAlreadyInMt5() {
    long c = cust("1000.00");
    long login = account(c, "0.00");
    FundTx t8 = pendingTransfer(c, login, "30.00", true);
    java.math.BigDecimal mt5Balance = mt5.balanceOf(login);
    int sends = mt5.sendsTo(login).size();
    openGate(25);
    checks.markChecked(t8.id(), "看了", finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 1);
    Map<String, Map<RestoreResume.Result, Integer>> r = confirm.resumeRound();
    assertThat(r.get(RestoreResume.TRANSFER)).containsEntry(RestoreResume.Result.DONE, 1);
    assertThat(status(t8.id())).isEqualTo("DONE");
    assertThat(mt5.sendsTo(login)).as("不再发").hasSize(sends);
    assertThat(mt5.balanceOf(login)).isEqualByComparingTo(mt5Balance);
    assertWallet(c, "970.00", "0.00");
  }

  /** 待办标题开头的张数（没有待办为 0） */
  static long todoCount(app.crm.home.api.TodoSource todo, AdminContext ctx) {
    List<app.crm.home.api.TodoItem> items = todo.items(ctx);
    return items.isEmpty() ? 0 : Long.parseLong(items.get(0).titleZh().substring(0, items.get(0).titleZh().indexOf(' ')));
  }

  /** 财务待办"划转待人工"那一条按这个数（FundManualTodoSource） */
  boolean inManualTodo(long id) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE type IN ('WALLET_TO_MT5','MT5_TO_WALLET') AND status='MANUAL' AND id=?", Long.class, id) == 1;
  }

  @Test
  @DisplayName("B7-4 查 MT5 失败：不发、下一轮再查（后面的出金照发）；连续 3 轮 → 待人工（MANUAL，进财务待办、清掉待核对标记、高危审计）、MT5 0 次")
  void mt5QueryFailsThreeTimes() {
    long c = cust("1000.00");
    long login = account(c, "0.00");
    FundTx t = pendingTransfer(c, login, "30.00", false);
    int sends = mt5.sendsTo(login).size();
    openGate(25);
    checks.markChecked(t.id(), "看了", finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 1);
    mt5.failFind = true;
    assertThat(confirm.resumeRound().get(RestoreResume.TRANSFER)).containsEntry(RestoreResume.Result.RETRY, 1);
    assertThat(confirm.resumeRound().get(RestoreResume.TRANSFER)).containsEntry(RestoreResume.Result.RETRY, 1);
    assertThat(status(t.id())).isEqualTo("PENDING");
    assertThat(confirm.resumeRound().get(RestoreResume.TRANSFER)).containsEntry(RestoreResume.Result.FAILED, 1);
    assertThat(status(t.id())).as("#159 审查 🟡1：有出口（待人工）").isEqualTo("MANUAL");
    assertThat(inManualTodo(t.id())).as("进财务待办").isTrue();
    assertThat(jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id=?", String.class, t.id())).isEqualTo("NONE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='恢复确认后转人工' AND object_id=? AND high_risk=1", Long.class, String.valueOf(t.id())))
        .isEqualTo(1L);
    mt5.failFind = false;
    assertThat(confirm.resumeRound()).as("转人工后不再自动发").isEmpty();
    assertThat(mt5.sendsTo(login)).hasSize(sends);
    assertWallet(c, "1000.00", "30.00");
  }

  @Test
  @DisplayName("B7-4（#159 审查 🟡1）：认领后、发 MT5 前进程崩了 → 标记已和认领一起清、单子是处理中有发出时刻；不会再被执行任务发；"
      + "现有的超时转状态不明 → 按单号查不到满 30 分钟 → 待人工（财务待办），全程 MT5 0 次")
  void crashAfterClaim() {
    long c = cust("1000.00");
    long login = account(c, "0.00");
    FundTx t = pendingTransfer(c, login, "30.00", false);
    int sends = mt5.sendsTo(login).size();
    openGate(25);
    checks.markChecked(t.id(), "看了", finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 1);
    mt5.crashOnSend = true;
    assertThatThrownBy(() -> confirm.resumeRound()).isInstanceOf(ContractMt5Fake.Crash.class);
    mt5.crashOnSend = false;
    Map<String, Object> row = jdbc.queryForMap("SELECT status, restore_check, sent_at_utc FROM fund_tx WHERE id=?", t.id());
    assertThat(row.get("status")).isEqualTo("PROCESSING");
    assertThat(row.get("restore_check")).as("清标记和认领同一事务").isEqualTo("NONE");
    assertThat(row.get("sent_at_utc")).isNotNull();
    assertThat(confirm.resumeRound()).as("不在清单里了，执行任务不会再发").isEmpty();
    // 现有出口：处理中超过 30 秒 → 状态不明 → 按单号查不到满 30 分钟 → 待人工
    jdbc.update("UPDATE fund_tx SET sent_at_utc = sent_at_utc - INTERVAL 1 MINUTE WHERE id=?", t.id());
    transfers.markStaleUnknown();
    assertThat(status(t.id())).isEqualTo("UNKNOWN");
    jdbc.update("UPDATE fund_tx SET unknown_at_utc = unknown_at_utc - INTERVAL 31 MINUTE, sent_at_utc = sent_at_utc - INTERVAL 31 MINUTE WHERE id=?", t.id());
    transfers.resolveUnknown();
    assertThat(status(t.id())).isEqualTo("MANUAL");
    assertThat(inManualTodo(t.id())).isTrue();
    assertThat(mt5.sendsTo(login)).as("没发过、也不重发").hasSize(sends);
    assertWallet(c, "1000.00", "30.00");
  }

  @Test
  @DisplayName("B7-4：恢复后发划转只认还标着待核对的单（锁后重看）：标记已被别处清掉的 → 跳过、MT5 0 次")
  void resumeRequiresMarkAfterLock() {
    long c = cust("1000.00");
    long login = account(c, "0.00");
    FundTx t = pendingTransfer(c, login, "30.00", false);
    int sends = mt5.sendsTo(login).size();
    openGate(25);
    checks.markChecked(t.id(), "看了", finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 1);
    jdbc.update("UPDATE fund_tx SET restore_check='NONE' WHERE id=?", t.id());
    assertThat(transfers.resumeAfterRestore(t.id())).isEqualTo(TransferService.Resumed.SKIPPED);
    assertThat(status(t.id())).isEqualTo("PENDING");
    assertThat(mt5.sendsTo(login)).hasSize(sends);
  }

  @Test
  @DisplayName("B7-4（#159 审查 🟡3）：标再发但挂起中的出金 → 预览单列（不计入合计、单号看得见）；挂起解除后执行任务发")
  void heldPayoutListedSeparately() {
    long c = cust("300.00");
    openGate(25);
    WithdrawalPayoutOps.View w = finConfirm(c, "50.00");
    checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, finance());
    tx(() -> payouts.add(w.id(), "RISK", app.crm.common.audit.Audit.Actor.system()));
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    assertThat(pre.get("totalCount")).as("不计入合计").isEqualTo(0);
    assertThat(nos(pre, RestoreResume.PAYOUT)).isEmpty();
    assertThat(group(pre, RestoreResume.PAYOUT).get("heldNos")).isEqualTo(List.of(w.txNo()));
    assertThat(group(pre, RestoreResume.PAYOUT).get("heldCount")).isEqualTo(1);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 0);
    confirm.resumeRound();
    assertThat(topupPayouts(w.txNo())).as("挂起中不发").isZero();
    tx(() -> payouts.remove(w.id(), "RISK", app.crm.common.audit.Audit.Actor.system()));
    assertThat(confirm.resumeRound().get(RestoreResume.PAYOUT)).containsEntry(RestoreResume.Result.SENT, 1);
    assertThat(topupPayouts(w.txNo())).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-4 AC-43-12：确认之后才审批通过的旧单（restore_check）→ 待财务确认、TopUP 0 次；核对标再发 → 执行任务直接发，不用再确认")
  void approvedAfterConfirm() {
    long c = cust("500.00");
    WithdrawalPayoutOps.View old = ops.submit(c, "TRC20", TRON_ADDRESS, m("40.00"), rid());
    openGate(25);
    jdbc.update("UPDATE fund_tx SET restore_check='PENDING_CHECK' WHERE id=?", old.id());
    AdminContext fin = finance();
    checks.markChecked(old.id(), "审批中，看了", fin);
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), (Integer) pre.get("totalCount"));
    confirm.resumeRound();
    long aid = ops.approvalId(old.id());
    Reviewer r = reviewer();
    tx(() -> center.claim(r, aid));
    tx(() -> {
      center.approve(r, aid);
      return null;
    });
    assertThat(status(old.id())).isEqualTo("PENDING_FIN_CONFIRM");
    assertThat(topupPayouts(old.txNo())).isZero();
    assertThat(confirm.resumeRound()).as("还没核对，不发").isEmpty();
    checks.verdict(old.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, fin);
    assertThat(confirm.resumeRound().get(RestoreResume.PAYOUT)).containsEntry(RestoreResume.Result.SENT, 1);
    assertThat(topupPayouts(old.txNo())).isEqualTo(1);
    assertThat(pending()).isFalse();
  }

  @Test
  @DisplayName("B7-4 拒绝：不在待确认 → RESTORE_NOT_PENDING；清单变了（摘要对不上）→ RESTORE_LIST_CHANGED；都不改 pending、不执行")
  void refusals() {
    assertThatThrownBy(() -> confirm.preview("Amos", "服务器命令·Amos", ID)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("RESTORE_NOT_PENDING"));
    long c = cust("500.00");
    openGate(25);
    long j = waitingAdjustment(c, AdjustmentOps.ADD, "5.00", AdjustmentOps.NORMAL);
    checks.markChecked(j, "看了", finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    long j2 = waitingAdjustment(c, AdjustmentOps.ADD, "6.00", AdjustmentOps.NORMAL);
    checks.markChecked(j2, "看了", finance());
    assertThatThrownBy(() -> confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), 1)).isInstanceOfSatisfying(BizException.class,
        e -> assertThat(e.code()).isEqualTo("RESTORE_LIST_CHANGED"));
    assertThat(pending()).isTrue();
    assertThat(status(j)).isEqualTo("APPROVED_WAITING");
    assertThat(confirmLogs("LIST_CHANGED")).isPositive();
  }

  // ------------------------------------------------------------------ 并发（闸门：另一条连接先锁住，两边都排上队再放）

  Connection migrate() throws SQLException {
    return DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getRequiredProperty("spring.flyway.password"));
  }

  void awaitQueued(int n, Future<?>... done) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (true) {
      long waiting;
      try (Connection c = migrate(); var st = c.createStatement();
          var rs = st.executeQuery("SELECT COUNT(DISTINCT REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits")) {
        rs.next();
        waiting = rs.getLong(1);
      }
      long finished = java.util.Arrays.stream(done).filter(Future::isDone).count();
      if (waiting + finished >= n) return;
      if (System.nanoTime() > end) throw new AssertionError("20 秒内没排上队（在等锁 " + waiting + "，做完 " + finished + "）");
      Thread.sleep(20);
    }
  }

  @Test
  @DisplayName("B7-4 并发：两个终端同时确认（闸门锁住 restore_state）→ 只一个成功，另一个 RESTORE_NOT_PENDING")
  void twoTerminals() throws Exception {
    long c = cust("500.00");
    openGate(25);
    long j = waitingAdjustment(c, AdjustmentOps.ADD, "5.00", AdjustmentOps.NORMAL);
    checks.markChecked(j, "看了", finance());
    String digest = (String) confirm.preview("Amos", "服务器命令·Amos", ID).get("digest");
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM restore_state WHERE id = 1 FOR UPDATE")) {
        ps.executeQuery().close();
      }
      Future<String> a = pool.submit(() -> attempt(digest));
      awaitQueued(1, a);
      Future<String> b = pool.submit(() -> attempt(digest));
      awaitQueued(2, a, b);
      gate.commit();
      assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS))).containsExactlyInAnyOrder("OK", "RESTORE_NOT_PENDING");
    } finally {
      pool.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action='恢复数据确认' AND at_utc >= ?", Long.class,
        Timestamp.valueOf(now().minusMinutes(5)))).isGreaterThanOrEqualTo(1);
  }

  String attempt(String digest) {
    try {
      confirm.confirm("Amos", "服务器命令·Amos", ID, digest, 1);
      return "OK";
    } catch (BizException e) {
      return e.code();
    }
  }

  /**
   * 执行任务发出金 vs 风控同时给这张单加挂起（两边都是 钱包行 → 出金单）。闸门锁住钱包行，两种先后各一次：
   * 执行任务先 → 已发（付款中）、挂起没加上；挂起先 → 不发、TopUP 0 次。不死锁、不会"挂起了还发"。
   */
  @Test
  @DisplayName("B7-4 并发：执行任务发出金 vs 加挂起，两种先后都对（闸门锁钱包行）")
  void resendVsSuspend() throws Exception {
    for (boolean jobFirst : new boolean[] {true, false}) {
      jdbc.update("DELETE FROM restore_state");
      long c = cust("300.00");
      openGate(25);
      WithdrawalPayoutOps.View w = finConfirm(c, "50.00");
      checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, finance());
      Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
      confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), (Integer) pre.get("totalCount"));
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try (Connection gate = migrate()) {
        gate.setAutoCommit(false);
        try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN' FOR UPDATE")) {
          ps.setLong(1, c);
          ps.executeQuery().close();
        }
        java.util.concurrent.Callable<Object> job = () -> confirm.resumeRound();
        java.util.concurrent.Callable<Object> hold = () -> tx(() -> payouts.add(w.id(), "RISK", app.crm.common.audit.Audit.Actor.system()));
        Future<Object> first = pool.submit(jobFirst ? job : hold);
        awaitQueued(1, first);
        Future<Object> second = pool.submit(jobFirst ? hold : job);
        awaitQueued(2, first, second);
        gate.commit();
        first.get(30, TimeUnit.SECONDS);
        second.get(30, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
      if (jobFirst) {
        assertThat(status(w.id())).as("执行任务先：已发").isEqualTo("PAYING");
        assertThat(topupPayouts(w.txNo())).isEqualTo(1);
      } else {
        assertThat(status(w.id())).as("挂起先：不发").isEqualTo("WAIT_PAYMENT");
        assertThat(payouts.activeReasons(w.id())).containsExactly("RISK");
        assertThat(topupPayouts(w.txNo())).isZero();
      }
    }
  }

  @Test
  @DisplayName("B7-4 并发：两轮执行任务同时跑（租约）→ 只一轮执行，TopUP 收到 1 次")
  void twoRounds() throws Exception {
    long c = cust("300.00");
    openGate(25);
    WithdrawalPayoutOps.View w = finConfirm(c, "50.00");
    checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, finance());
    Map<String, Object> pre = confirm.preview("Amos", "服务器命令·Amos", ID);
    confirm.confirm("Amos", "服务器命令·Amos", ID, (String) pre.get("digest"), (Integer) pre.get("totalCount"));
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection gate = migrate()) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN' FOR UPDATE")) {
        ps.setLong(1, c);
        ps.executeQuery().close();
      }
      Future<Map<String, Map<RestoreResume.Result, Integer>>> a = pool.submit(() -> confirm.resumeRound());
      awaitQueued(1, a);
      Future<Map<String, Map<RestoreResume.Result, Integer>>> b = pool.submit(() -> confirm.resumeRound());
      assertThat(b.get(30, TimeUnit.SECONDS)).as("拿不到租约的那一轮什么都不做").isEmpty();
      gate.commit();
      assertThat(a.get(30, TimeUnit.SECONDS).get(RestoreResume.PAYOUT)).containsEntry(RestoreResume.Result.SENT, 1);
    } finally {
      pool.shutdownNow();
    }
    assertThat(topupPayouts(w.txNo())).isEqualTo(1);
  }

  /**
   * #157 复审 ③（审查变异 M8 没抓到）：现有自动重发 resendRound 选单（普通读）时这张单还没打再发标记，锁上之前被标了 → 锁后重读看到标记、不发。
   * 闸门锁住钱包行并在同一事务里给单子打标，resendRound 选完单排上队再放；对照组不打标 → 照发（证明这个用例看得到"发了"）。
   */
  @Test
  @DisplayName("B7-4 并发：resendRound 选单后、加锁前被标了再发 → 锁后重读不发（TopUP 0 次，等执行任务发）；对照：不打标照发")
  void resendRoundRechecksMarkAfterLock() throws Exception {
    for (boolean mark : new boolean[] {true, false}) {
      jdbc.update("DELETE FROM restore_state");
      long c = cust("300.00");
      openGate(25);
      WithdrawalPayoutOps.View w = finConfirm(c, "40.00");
      checks.verdict(w.id(), RestoreCheckService.RESEND, "TopUP 查无此单", wallClock(), null, null, finance());
      jdbc.update("DELETE FROM restore_state");
      jdbc.update("UPDATE fund_tx SET restore_check='NONE' WHERE id=?", w.id());
      ExecutorService pool = Executors.newFixedThreadPool(1);
      try (Connection gate = migrate()) {
        gate.setAutoCommit(false);
        try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM wallet WHERE customer_id = ? AND kind = 'MAIN' FOR UPDATE")) {
          ps.setLong(1, c);
          ps.executeQuery().close();
        }
        Future<Integer> round = pool.submit(() -> payouts.resendRound());
        awaitQueued(1, round);
        if (mark) {
          try (PreparedStatement ps = gate.prepareStatement("UPDATE fund_tx SET restore_check='PENDING_CHECK' WHERE id = ?")) {
            ps.setLong(1, w.id());
            ps.executeUpdate();
          }
        }
        gate.commit();
        round.get(30, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }
      if (mark) {
        assertThat(status(w.id())).as("标了再发：resendRound 不捡").isEqualTo("WAIT_PAYMENT");
        assertThat(topupPayouts(w.txNo())).isZero();
      } else {
        assertThat(status(w.id())).as("对照：没标照发").isEqualTo("PAYING");
        assertThat(topupPayouts(w.txNo())).isEqualTo(1);
      }
    }
  }

  static Map<String, Object> map(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }
}
