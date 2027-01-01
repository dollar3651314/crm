package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.admin.api.AdminContext;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.FundTx;
import app.crm.funds.api.FundTxService;
import app.crm.funds.api.FundTxStatus;
import app.crm.funds.api.FundsHealth;
import app.crm.funds.transfer.AccountTransferService;
import app.crm.funds.transfer.TransferService;
import app.crm.home.api.TodoItem;
import app.crm.home.api.TodoSource;
import app.crm.recon.api.ReconOps;
import app.crm.testsupport.LockWaits;
import app.crm.testsupport.MutableClock;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;

/**
 * crm-transfer-child-manual#1（#239 审查 🟡1）：互转子单转待人工后，财务在后台核对 MT5 后标完成 / 标失败，父单按两段的结果推进。
 *
 * <p>主流程：子单状态不明满 30 分钟 → 待人工（财务待办 +1）→ 财务标完成 / 标失败（原因必填、高危审计）→
 * 第一段：标完成 = 入账、冻结、建第二段并发出；标失败 = 父单失败、钱没动。
 * 第二段：标完成 = 结算冻结、父单完成；标失败 = <b>钱仍冻结、父单处理中</b>（R-06-07 / N12 ⑤，主会话 12-29 选 A），等日对账：
 * MT5 查不到 → 解冻、父单部分完成、E-16；查到 → 子单改判完成、父单完成。并发（两人同时处理同一张）、重复提交只成一次；超管单人完成标出来并发高级提醒。
 *
 * <p>和 {@link TransferReconDbTest} 用同一套配置（可调时钟、假 MT5；令牌文件各用各的，OpsTokenFileIsolationTest）；每个用例用 1990～2009 年里的一天，结束删这一天的日结记录、对账批次和差异。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-transfer-child-manual"})
@ActiveProfiles("test")
@Import(TransferReconDbTest.Config.class)
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class TransferChildManualDbTest extends AccountTransferContractSupport {
  private static final AtomicLong DAYS = new AtomicLong(Math.floorMod(System.nanoTime() + 3500, 7000L));

  @Autowired AccountTransferService accountTransfers;
  @Autowired TransferService transfers;
  @Autowired FundTxService funds;
  @Autowired ReconOps recon;
  @Autowired MutableClock clock;
  @Autowired TransferReconDbTest.Flaky flaky;
  @Autowired FundsHealth health;
  @Autowired List<TodoSource> todoSources;
  @Autowired Environment env;

  LocalDate day;

  @BeforeEach
  void setDay() {
    day = LocalDate.of(1990, 1, 1).plusDays(DAYS.getAndAdd(3) % 7000);
    clock.set(ServerTime.toUtc(day.atTime(10, 0), ServerTime.Pass.FIRST));
    flaky.failFind = false;
    clearDays();
  }

  @AfterEach
  void cleanUp() {
    flaky.failFind = false;
    clearDays();
  }

  void clearDays() {
    try (Connection c = LockWaits.connect(env)) {
      for (String t : List.of("settle_run", "recon_batch", "recon_diff")) {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE server_day BETWEEN ? AND ?")) {
          ps.setDate(1, Date.valueOf(day));
          ps.setDate(2, Date.valueOf(day.plusDays(1)));
          ps.executeUpdate();
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  // ------------------------------------------------------------------ 造数、读数

  /** 财务（角色 fn，只有 ZJ-01 / ZJ-04，数据范围全部）；不是超管 */
  static AdminContext finance(long staffId) {
    return new AdminContext(staffId, "财务" + staffId, "fn" + staffId + "@example.test", "fn", Set.of("ZJ-01", "ZJ-04"), "127.0.0.1", "x", false, "ALL");
  }

  static AdminContext superAdmin() {
    return new AdminContext(9L, "超管", "sa@example.test", "sa", Set.of(), "127.0.0.1", "x", false, "ALL");
  }

  record Made(long customer, long a, long b, long parent, long child) {}

  /**
   * 客户钱包 1000、A 账号 500；互转 100。leg 那一段的 MT5 回包丢了（mode 决定 MT5 到底执行没有，执行了也先"看不见"）→ 状态不明 →
   * 31 分钟后查一轮查不到 → 待人工。另一段照常完成。
   */
  Made manual(int leg, ContractMt5Fake.Mode mode) {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(leg == 1 ? a : b, mode);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    long child = ((Number) children(v.parent().id()).get(leg - 1).get("id")).longValue();
    assertThat(funds.byId(child).status()).as("回包丢了 = 状态不明").isEqualTo(FundTxStatus.UNKNOWN);
    clock.advance(Duration.ofMinutes(31));
    ops.resolveRound();
    assertThat(funds.byId(child).status()).as("满 30 分钟查不到 → 待人工").isEqualTo(FundTxStatus.MANUAL);
    assertThat(funds.byId(v.parent().id()).status()).isEqualTo(FundTxStatus.PROCESSING);
    return new Made(c, a, b, v.parent().id(), child);
  }

  String status(long id) {
    return jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id);
  }

  long manualAudits(long child) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action IN ('资金单标完成', '资金单标失败')",
        Long.class, String.valueOf(child));
  }

  /** 这张子单这条高危审计里某个 JSON 字段（没有为 null） */
  String auditJson(long child, String action, String column, String path) {
    return jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(" + column + ", ?)) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = ?"
        + " AND high_risk = 1", String.class, path, String.valueOf(child), action);
  }

  long ledgerRows(long customer) {
    return ledger(customer).size();
  }

  long adminAloneAlerts(String txNo) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE open_key = ? AND level = 'HIGH'", Long.class, "ADMIN_ALONE:" + txNo);
  }

  void rejected(Runnable call, int status, String code) {
    try {
      call.run();
    } catch (BizException e) {
      assertThat(e.status()).isEqualTo(status);
      assertThat(e.code()).isEqualTo(code);
      return;
    }
    throw new AssertionError("应该被拒（" + code + "）");
  }

  long fundManualTodo(AdminContext ctx) {
    TodoSource s = todoSources.stream().filter(x -> "FUND_MANUAL".equals(x.source())).findFirst().orElseThrow();
    List<TodoItem> items = s.items(ctx);
    if (items.isEmpty()) return 0;
    return Long.parseLong(items.get(0).titleZh().split(" ")[0]);
  }

  void refill() {
    jdbc.update("INSERT INTO settle_run (server_day, refill_deals, refill_pages, refill_last_partial, refill_done_utc) VALUES (?, 0, 1, 1, ?)",
        Date.valueOf(day), Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
  }

  void nextNight() {
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 20), ServerTime.Pass.FIRST));
  }

  Map<String, Object> portalRow(long customer) {
    return transfers.history(customer).get(0);
  }

  @Autowired app.crm.funds.records.FundRecordsService records;

  /** 门户资金记录页（不是划转页）里这位客户的互转父单那一行（资金第 14 条，crm-batch-b#2） */
  @SuppressWarnings("unchecked")
  Map<String, Object> recordsRow(long customer) {
    List<Map<String, Object>> items = (List<Map<String, Object>>) records.list(customer, "all", null, null, "TRANSFER", null).get("items");
    return items.stream().filter(m -> "TRANSFER_PARENT".equals(m.get("type"))).findFirst().orElseThrow();
  }

  // ------------------------------------------------------------------ 用例

  @Test
  @DisplayName("两段都完成（第二段标完成）：财务待办 +1 → MT5 里有 → 标完成：结算冻结、子单和父单完成、E-16、高危审计；同一张再标完成 / 标失败 409、什么都不动")
  void secondLegMarkedDone() {
    AdminContext fn = finance(101L);
    long todoBefore = fundManualTodo(fn);
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    assertThat(fundManualTodo(fn)).as("互转子单待人工也进财务待办").isEqualTo(todoBefore + 1);
    assertWallet(x.customer(), "1100.00", "100.00", "1000.00", "0.00");

    Map<String, Object> r = accountTransfers.markDone(fn, x.child(), "MT5 里查到这笔");

    assertThat(r).containsEntry("status", "DONE");
    assertThat(status(x.child())).isEqualTo("DONE");
    assertThat(status(x.parent())).as("两段都完成 → 整单完成").isEqualTo("DONE");
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
    assertThat(mt5.balanceOf(x.b())).as("MT5 只加一次（人工处理不发 MT5）").isEqualByComparingTo("100.00");
    assertThat(mt5.sendsTo(x.b())).hasSize(1);
    assertThat(notices(x.customer(), "E-16")).singleElement().asString().contains("已转入账号 " + x.b());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '资金单标完成' AND high_risk = 1"
        + " AND actor_type = 'STAFF' AND actor_id = 101 AND reason = 'MT5 里查到这笔'", Long.class, String.valueOf(x.child()))).isEqualTo(1);
    assertThat(auditJson(x.child(), "资金单标完成", "after_json", "$.adminAlone")).as("财务本人做的不标管理员单人完成").isNull();
    assertThat(auditJson(x.child(), "资金单标完成", "after_json", "$.parentStatus")).isEqualTo("DONE");
    assertThat(adminAloneAlerts(funds.byId(x.child()).txNo())).isZero();
    assertThat(fundManualTodo(fn)).isEqualTo(todoBefore);

    // 重复提交（同一人再点）、处理完再标失败：409，钱、单、审计都不动
    long audits = manualAudits(x.child());
    long ledger = ledgerRows(x.customer());
    rejected(() -> accountTransfers.markDone(fn, x.child(), "再点一次"), 409, "NOT_MANUAL");
    rejected(() -> accountTransfers.markFailed(fn, x.child(), "改主意"), 409, "NOT_MANUAL");
    assertThat(manualAudits(x.child())).isEqualTo(audits);
    assertThat(ledgerRows(x.customer())).isEqualTo(ledger);
    assertThat(status(x.parent())).isEqualTo("DONE");
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
  }

  @Test
  @DisplayName("两段都完成（第一段标完成）：第一段 A → 钱包待人工，MT5 里有 → 标完成：入账、冻结、建第二段并发出，第二段完成 → 父单完成；A 只扣一次")
  void firstLegMarkedDoneThenSecondSent() {
    Made x = manual(1, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    assertThat(children(x.parent())).as("第一段没查清前不建第二段").hasSize(1);
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");

    accountTransfers.markDone(finance(102L), x.child(), "MT5 里 A 已扣");

    assertThat(children(x.parent())).hasSize(2).allMatch(c -> "DONE".equals(c.get("status")));
    assertThat(status(x.parent())).isEqualTo("DONE");
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    assertThat(mt5.balanceOf(x.a())).as("A 只扣一次").isEqualByComparingTo("400.00");
    assertThat(mt5.balanceOf(x.b())).isEqualByComparingTo("100.00");
    assertThat(mt5.sendsTo(x.a())).hasSize(1);
    assertThat(mt5.sendsTo(x.b())).hasSize(1);
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
    assertThat(auditJson(x.child(), "资金单标完成", "after_json", "$.parentStatus")).as("第一段标完成时父单还在处理中（第二段刚发出）").isEqualTo("PROCESSING");
  }

  @Test
  @DisplayName("第一段标失败：MT5 里确认没扣 A → 子单失败、父单失败、钱包和 MT5 都不动、不建第二段、E-16 写钱没有动")
  void firstLegMarkedFailed() {
    Made x = manual(1, ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);
    long ledger = ledgerRows(x.customer());

    accountTransfers.markFailed(finance(103L), x.child(), "MT5 里没有这笔");

    assertThat(status(x.child())).isEqualTo("FAILED");
    assertThat(status(x.parent())).isEqualTo("FAILED");
    assertThat(children(x.parent())).hasSize(1);
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledgerRows(x.customer())).as("钱包一条流水都没多").isEqualTo(ledger);
    assertThat(mt5.balanceOf(x.a())).isEqualByComparingTo("500.00");
    assertThat(notices(x.customer(), "E-16")).singleElement().asString().contains("钱没有动");
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
  }

  @Test
  @DisplayName("第一段完成、第二段标失败（R-06-07）：钱仍冻结、父单处理中、门户\"正在核对\"→ 次日日对账 MT5 查不到 → 解冻退回钱包、父单部分完成、E-16；再跑不退第二次")
  void secondLegMarkedFailedThenUnfrozen() {
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_NOT_EXECUTED);

    accountTransfers.markFailed(finance(104L), x.child(), "MT5 里 B 没有这笔");

    assertThat(status(x.child())).isEqualTo("FAILED");
    assertThat(status(x.parent())).as("等日对账期间父单仍是处理中").isEqualTo("PROCESSING");
    assertWallet(x.customer(), "1100.00", "100.00", "1000.00", "0.00");
    assertThat(health.checkCustomer(x.customer()).mismatches()).as("标失败、还没解冻：算冻着（FundsHealth 新加的一档），钱包核对对得上").isEmpty();
    assertThat(portalRow(x.customer())).containsEntry("status", "PROCESSING").containsEntry("checking", true);
    assertThat(recordsRow(x.customer())).as("资金记录页同一句（资金第 14 条）").containsEntry("status", "PROCESSING").containsEntry("checking", true);
    assertThat(notices(x.customer(), "E-16")).singleElement().asString().contains("还在核对").contains("金额仍冻结");
    assertThat(auditJson(x.child(), "资金单标失败", "extra_json", "$.stillFrozen")).isEqualTo("true");
    assertThat(auditJson(x.child(), "资金单标失败", "after_json", "$.parentStatus")).isEqualTo("PROCESSING");

    refill();
    nextNight();
    recon.runMt5(day);

    assertThat(status(x.parent())).as("解冻后父单部分完成").isEqualTo("PARTIAL");
    assertThat(status(x.child())).isEqualTo("FAILED");
    assertWallet(x.customer(), "1100.00", "0.00", "1100.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT unfrozen_at_utc FROM fund_tx WHERE id = ?", LocalDateTime.class, x.child())).isNotNull();
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
    assertThat(portalRow(x.customer())).containsEntry("status", "PARTIAL").doesNotContainKey("checking");
    assertThat(recordsRow(x.customer())).containsEntry("status", "PARTIAL").doesNotContainKey("checking");
    assertThat(notices(x.customer(), "E-16")).hasSize(2).last().asString().contains("已到钱包，但没有转入账号 " + x.b());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '划转标失败日对账后解冻'",
        Long.class, String.valueOf(x.child()))).isEqualTo(1);
    assertThat(mt5.balanceOf(x.b())).isEqualByComparingTo("0.00");

    recon.runMt5(day);
    assertWallet(x.customer(), "1100.00", "0.00", "1100.00", "0.00");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind = 'UNFREEZE'", Long.class, x.child())).as("只解冻一次").isEqualTo(1);
    assertThat(notices(x.customer(), "E-16")).hasSize(2);
    assertLedgerChain(x.customer());
  }

  @Test
  @DisplayName("跨日：D 日 23:58 建的互转，MT5 D+1 00:01 才给 B 记账；财务标了失败 → 日对账实时查到 → 子单改判完成、父单完成、结算冻结（不解冻、钱不重复）")
  void secondLegMarkedFailedButFoundAcrossMidnight() {
    clock.set(ServerTime.toUtc(day.plusDays(1).atTime(0, 1), ServerTime.Pass.FIRST));
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    LocalDateTime created = LocalDateTime.ofInstant(ServerTime.toUtc(day.atTime(23, 58), ServerTime.Pass.FIRST), ZoneOffset.UTC);
    jdbc.update("UPDATE fund_tx SET created_at = ? WHERE id IN (?, ?)", created, x.child(), x.parent());
    accountTransfers.markFailed(finance(105L), x.child(), "MT5 里暂时没看到");
    assertWallet(x.customer(), "1100.00", "100.00", "1000.00", "0.00");
    mt5.reveal(x.b());
    refill();
    nextNight();
    clock.advance(Duration.ofMinutes(40));

    recon.runMt5(day);

    assertThat(status(x.child())).as("改判完成").isEqualTo("DONE");
    assertThat(status(x.parent())).as("父单完成").isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT unfrozen_at_utc FROM fund_tx WHERE id = ?", LocalDateTime.class, x.child())).as("不解冻").isNull();
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    assertThat(mt5.balanceOf(x.b())).as("B 只加一次").isEqualByComparingTo("100.00");
    assertThat(jdbc.queryForObject("SELECT mt5_deal FROM fund_tx WHERE id = ?", String.class, x.child())).isEqualTo(onlySendTo(x.b()).ticket());
    // #327 审查 crm-review#57 🟢2：后台"全部资金单"详情（transferFields 的 MT5 成交号那一格）确实回了 deal 号
    assertThat(transfers.detail(finance(105L), x.child())).containsEntry("mt5Deal", onlySendTo(x.b()).ticket());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind = 'UNFREEZE'", Long.class, x.child())).isZero();
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
    assertThat(portalRow(x.customer())).containsEntry("status", "DONE").doesNotContainKey("checking");
    assertThat(recordsRow(x.customer())).containsEntry("status", "DONE").doesNotContainKey("checking");
    assertThat(notices(x.customer(), "E-16")).last().asString().contains("已转入账号 " + x.b());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", Long.class, x.customer())).as("不出调账单").isZero();

    recon.runMt5(day);
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    assertLedgerChain(x.customer());
  }

  @Test
  @DisplayName("并发处理同一张：两个财务同时一个标完成、一个标失败（闸门挡在客户行上，两个都排上队）→ 只成一个，另一个 409 NOT_MANUAL；钱只动一次、审计只一条")
  void concurrentSameChild() throws Exception {
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    long audits = manualAudits(x.child());
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<Future<String>> fs = new ArrayList<>();
    try (Connection gate = LockWaits.connect(env)) {
      gate.setAutoCommit(false);
      try (PreparedStatement ps = gate.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
        ps.setLong(1, x.customer());
        ps.executeQuery().close();
      }
      long t = LockWaits.threadId(gate);
      fs.add(pool.submit(() -> outcome(() -> accountTransfers.markDone(finance(106L), x.child(), "甲：MT5 里有"))));
      fs.add(pool.submit(() -> outcome(() -> accountTransfers.markFailed(finance(107L), x.child(), "乙：MT5 里没有"))));
      LockWaits.await(env, t, () -> LockWaits.waitingFor(env, t), 2, fs, "两个财务的处理（等客户行闸门）");
      gate.commit();
    }
    List<String> results = new ArrayList<>();
    for (Future<String> f : fs) results.add(f.get());
    pool.shutdown();

    assertThat(results).as("一个成、一个 409").containsExactlyInAnyOrder(results.contains("DONE") ? "DONE" : "FAILED", "NOT_MANUAL");
    assertThat(manualAudits(x.child())).as("审计只一条").isEqualTo(audits + 1);
    assertThat(health.checkCustomer(x.customer()).mismatches()).isEmpty();
    if (results.contains("DONE")) {
      assertThat(status(x.parent())).isEqualTo("DONE");
      assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ? AND kind = 'SETTLE'", Long.class, x.child())).isEqualTo(1);
    } else {
      assertThat(status(x.parent())).isEqualTo("PROCESSING");
      assertWallet(x.customer(), "1100.00", "100.00", "1000.00", "0.00");
      // 收尾：让日对账判掉（MT5 其实有 → 改判完成），不留进行中的父单给别的类
      mt5.reveal(x.b());
      refill();
      nextNight();
      recon.runMt5(day);
      assertThat(status(x.parent())).isEqualTo("DONE");
      assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
    }
  }

  /** 成功回状态，被拒回错误码 */
  static String outcome(java.util.function.Supplier<Map<String, Object>> call) {
    try {
      return String.valueOf(call.get().get("status"));
    } catch (BizException e) {
      return e.code();
    }
  }

  @Test
  @DisplayName("超管单人完成（项目地图第 92 条）：超管自己标完成照常推进，审计标\"管理员单人完成\"，发一条高级提醒")
  void superAdminAlone() {
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    String txNo = funds.byId(x.child()).txNo();
    try {
      accountTransfers.markDone(superAdmin(), x.child(), "超管核过 MT5");

      assertThat(status(x.parent())).isEqualTo("DONE");
      assertThat(auditJson(x.child(), "资金单标完成", "after_json", "$.adminAlone")).startsWith("管理员单人完成");
      assertThat(adminAloneAlerts(txNo)).as("高级提醒一条").isEqualTo(1);
    } finally {
      jdbc.update("DELETE FROM mt_alert WHERE open_key = ?", "ADMIN_ALONE:" + txNo);
    }
  }

  @Test
  @DisplayName("不在数据范围（只看本人名下、这位客户不是他的）→ 404，记越权访问，钱、单、审计不动；没写原因 400；父单不能人工标")
  void scopeReasonAndParent() {
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AdminContext own = new AdminContext(108L, "销售财务", "own@example.test", "fn", Set.of("ZJ-01", "ZJ-04"), "127.0.0.1", "x", false, "OWN");
    long audits = manualAudits(x.child());
    long denied = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = 108 AND action = '越权访问'", Long.class);
    rejected(() -> accountTransfers.markDone(own, x.child(), "MT5 里有"), 404, FundTxService.FUND_TX_NOT_FOUND);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = 108 AND action = '越权访问'", Long.class)).isEqualTo(denied + 1);
    rejected(() -> accountTransfers.markDone(finance(109L), x.child(), " "), 400, "REASON_REQUIRED");
    rejected(() -> transfers.markDone(finance(109L), x.parent(), "父单"), 409, "NOT_SUPPORTED");
    assertThat(transfers.isTransferChild(x.child())).isTrue();
    assertThat(transfers.isTransferChild(x.parent())).isFalse();
    assertThat(manualAudits(x.child())).isEqualTo(audits);
    assertThat(status(x.child())).isEqualTo("MANUAL");
    assertThat(status(x.parent())).isEqualTo("PROCESSING");
    assertWallet(x.customer(), "1100.00", "100.00", "1000.00", "0.00");
    // 收尾：有权限的财务照常标完成（被拒的几次没有挡住正常处理），不留进行中的单
    accountTransfers.markDone(finance(109L), x.child(), "MT5 里有");
    assertThat(status(x.parent())).isEqualTo("DONE");
  }

  @Test
  @DisplayName("#337 复审 🟡1：待人工的子单也由定时补查自动复查——转待人工后 MT5 才看得见这笔，下一轮补查改判完成、父单完成，财务待办不再有它")
  void manualChildRecheckedByRound() {
    Made x = manual(2, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    // 财务待办按这个口径数（FundManualTodoSource）；只看这一张，不比总数（测试库里有别的用例留下的待人工单）
    String inTodo = "SELECT COUNT(*) FROM fund_tx WHERE id = ? AND type IN ('WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD') AND status = 'MANUAL'";
    assertThat(jdbc.queryForObject(inTodo, Long.class, x.child())).as("补查前这张在财务待办里").isEqualTo(1);
    mt5.reveal(x.b());
    clock.advance(Duration.ofMinutes(1));
    ops.resolveRound();
    assertThat(status(x.child())).as("待人工子单被自动复查、查到就改判完成").isEqualTo("DONE");
    assertThat(status(x.parent())).as("父单完成").isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT mt5_deal FROM fund_tx WHERE id = ?", String.class, x.child())).isEqualTo(onlySendTo(x.b()).ticket());
    assertThat(jdbc.queryForObject(inTodo, Long.class, x.child())).as("这张不在财务待办里了").isZero();
    assertThat(manualAudits(x.child())).as("不是人工标的").isZero();
    assertWallet(x.customer(), "1000.00", "0.00", "1000.00", "0.00");
  }
}
