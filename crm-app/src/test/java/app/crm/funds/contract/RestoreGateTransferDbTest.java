package app.crm.funds.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.funds.api.AccountTransferOps;
import app.crm.funds.api.AdjustmentOps;
import app.crm.funds.transfer.TransferJobs;
import app.crm.funds.transfer.TransferService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import app.crm.restore.api.RestoreConversion;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

/**
 * 第 7 批 B7-2：恢复数据待确认时划转（两个方向）、互转、调账的出口都停（R-43-01、R-06-03、Q5 A）。
 * 每条用例核"假 MT5 收到 0 次"（{@link ContractMt5Fake#sendsTo}）和钱包没动；被拒的核没建单、审计条数不变。
 */
@SpringBootTest(properties = {
    "crm.transfer.stale-scan-ms=3600000", "crm.transfer.stale-scan-initial-delay-ms=3600000",
    "crm.transfer.unknown-query-ms=3600000", "crm.transfer.unknown-query-initial-delay-ms=3600000",
    "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-b72-restore-transfer"})
@ActiveProfiles("test")
@Import(AccountTransferContractSupport.Config.class)
class RestoreGateTransferDbTest extends AccountTransferContractSupport {
  @Autowired
  TransferService transfers;
  @Autowired
  TransferJobs jobs;
  @Autowired
  AdjustmentOps adjustments;
  @Autowired
  ApprovalCenter center;
  @Autowired
  app.crm.funds.transfer.TransferSettings switches;

  static final String SA = "超管·开关";

  /** 划转开关这一行开始时的样子：后台写会改 updated_at / updated_by，用例结束整行改回（arch/SharedRowsGuard，同 RestoreOrphanTest 的出金开关） */
  List<Map<String, Object>> switchRow;

  @org.junit.jupiter.api.BeforeEach
  void keepSwitchRow() {
    switchRow = jdbc.queryForList("SELECT * FROM sys_param WHERE param_key = 'TRANSFER_ENABLED'");
  }

  void openGate() {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc) VALUES (1, 1, UTC_TIMESTAMP(3))");
  }

  @AfterEach
  void closeGate() {
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("DELETE FROM sys_param WHERE param_key = 'TRANSFER_ENABLED'");
    for (Map<String, Object> r : switchRow) {
      jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)", r.get("param_key"), r.get("param_value"),
          r.get("updated_at"), r.get("updated_by"));
    }
    jdbc.update("UPDATE sys_param SET param_value = '1' WHERE param_key = 'TRANSFER_ENABLED'");
  }

  long fundTx(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", Long.class, customerId);
  }

  long audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
  }

  List<Map<String, Object>> children(long parentId) {
    return jdbc.queryForList("SELECT id, status FROM fund_tx WHERE parent_tx_id = ? ORDER BY id", parentId);
  }

  /** 三个提交入口都被拒同一个码：不建单、不冻结、不调 MT5、审计不变 */
  void assertAllSubmitsRejected(String code) {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    long before = fundTx(c);
    long auditBefore = audits();
    assertRejected(() -> transfers.walletToMt5(c, a, m("10.00"), rid()), 409, code, "");
    assertRejected(() -> transfers.mt5ToWallet(c, a, m("10.00"), rid()), 409, code, "");
    assertRejected(() -> ops.submit(c, a, b, m("10.00"), rid()), 409, code, "");
    assertThat(fundTx(c)).as("没建单").isEqualTo(before);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(counting.freezesOf(c)).as("没冻结").isEmpty();
    assertThat(mt5.sendsTo(a, b)).as("假 MT5 收到 0 次").isEmpty();
    assertThat(audits()).as("审计条数不变").isEqualTo(auditBefore);
  }

  @Test
  @DisplayName("B7-2 划转两个方向、互转：闸门为真 → 409 RESTORE_PENDING，不建单、不冻结、MT5 0 次")
  void submitsRejectedWhilePending() {
    openGate();
    assertAllSubmitsRejected("RESTORE_PENDING");
  }

  @Test
  @DisplayName("B7-2 Q5 A 划转开关 TRANSFER_ENABLED=0 → 409 TRANSFER_DISABLED（R-06-03），同样没有副作用")
  void submitsRejectedWhenSwitchOff() {
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'TRANSFER_ENABLED'", String.class))
        .as("迁移种子：默认开").isEqualTo("1");
    jdbc.update("UPDATE sys_param SET param_value = '0' WHERE param_key = 'TRANSFER_ENABLED'");
    assertAllSubmitsRejected("TRANSFER_DISABLED");
  }

  long switchParam() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM sys_param WHERE param_key = 'TRANSFER_ENABLED' AND param_value = '0'", Long.class);
  }

  /** 后台"划转 / 互转"开关被拒：码对、开关还是关、审计条数不变、没有一行改了 updated_by */
  void assertSwitchRefused(String reason, int status, String code, String text) {
    long auditBefore = audits();
    assertRejected(() -> switches.update(true, reason, 9001L, SA, "127.0.0.1"), status, code, text);
    assertThat(switchParam()).as("开关还是关").isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT updated_by FROM sys_param WHERE param_key = 'TRANSFER_ENABLED'", Long.class)).as("没人写过这一行").isNull();
    assertThat(audits()).as("被拒不记审计").isEqualTo(auditBefore);
  }

  long openOrphan(long customerId) {
    String ref = "tsw-" + UUID.randomUUID();
    jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, crm_amount, status, found_at_utc, last_seen_at_utc, seen_count)"
        + " VALUES (CURRENT_DATE, 'TOPUP', 'RESTORE_ORPHAN_PAYOUT', ?, ?, 50.00, 'OPEN', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 1)", ref, customerId);
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE ref_no = ?", Long.class, ref);
  }

  @Test
  @DisplayName("第七批验收主线（插队 crm-transfer-switch）：恢复后划转开关是关的 → 待确认时超管打不开（409 RESTORE_PENDING）→ 确认后有孤儿差异仍打不开（409 RESTORE_ORPHANS_OPEN）"
      + "，被拒都不写开关、不记审计 → 差异处理完超管打开（高危审计带原因）→ 客户能划转，假 MT5 收到 1 次")
  void restoreConfirmedThenAdminTurnsOnThenCustomerTransfers() {
    // 别的用例留下的孤儿差异不算这个用例的（放行条件是全局的）：先标已处理（同 RestoreOrphanTest）
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT', 'RESTORE_ORPHAN_DEPOSIT', 'RESTORE_ORPHAN_DEAL')");
    // 恢复 SQL 写的样子（deploy/crm：updated_by = NULL）
    jdbc.update("UPDATE sys_param SET param_value = '0', updated_by = NULL WHERE param_key = 'TRANSFER_ENABLED'");
    openGate();
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    assertThat(switches.snapshot().enabled()).isFalse();
    assertSwitchRefused("恢复后打开划转", 409, "RESTORE_PENDING", "恢复数据待确认");

    long orphan = openOrphan(c);
    jdbc.update("UPDATE restore_state SET pending = 0, confirmed_at_utc = UTC_TIMESTAMP(3)");
    assertSwitchRefused("恢复后打开划转", 409, "RESTORE_ORPHANS_OPEN", "还有 1 条恢复后孤儿差异未处理");
    // #167 复审 🟡1：带 reason = TRANSFER，后台按它取"划转 / 互转开关打不开"的文案（不是出金的）
    // #167 复审遗留 🟡：原来 try/catch 不抛也算过，改成必须抛
    assertThatThrownBy(() -> switches.update(true, "恢复后打开划转", 9001L, SA, "127.0.0.1"))
        .isInstanceOfSatisfying(app.crm.common.error.BizException.class,
            e -> assertThat(e.extra()).containsEntry("reason", "TRANSFER").containsEntry("count", 1));
    assertRejected(() -> transfers.walletToMt5(c, a, m("10.00"), rid()), 409, "TRANSFER_DISABLED", "划转暂停");
    // 关掉不拦（开关已经关着，再关一次照样写审计）
    assertThat(switches.update(false, "确认关着", 9001L, SA, "127.0.0.1").enabled()).isFalse();

    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE id = ?", orphan);
    long auditBefore = audits();
    assertThat(switches.update(true, "恢复已确认、孤儿差异处理完", 9001L, SA, "127.0.0.1").enabled()).isTrue();
    assertThat(switchParam()).as("开关打开").isZero();
    assertThat(audits()).isEqualTo(auditBefore + 1);
    Map<String, Object> au = jdbc.queryForMap("SELECT action, high_risk, reason, actor_name, CAST(after_json AS CHAR) AS after_json FROM audit_log"
        + " WHERE object_type = 'sys_param' AND object_id = 'TRANSFER_ENABLED' ORDER BY id DESC LIMIT 1");
    assertThat(au.get("action")).isEqualTo("打开划转");
    assertThat(au.get("high_risk")).as("高危审计").isEqualTo(Boolean.TRUE);
    assertThat(au.get("reason")).isEqualTo("恢复已确认、孤儿差异处理完");
    assertThat(au.get("actor_name")).isEqualTo(SA);
    assertThat((String) au.get("after_json")).contains("true");

    long before = fundTx(c);
    transfers.walletToMt5(c, a, m("10.00"), rid());
    assertThat(fundTx(c)).as("建了划转单").isEqualTo(before + 1);
    assertThat(mt5.sendsTo(a)).as("假 MT5 收到 1 次").hasSize(1);
  }

  @Test
  @DisplayName("划转开关的细节：没写原因 400、不写不记审计；开着时关掉不看恢复状态（待确认、有孤儿差异都能关）")
  void switchReasonAndTurnOff() {
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT', 'RESTORE_ORPHAN_DEPOSIT', 'RESTORE_ORPHAN_DEAL')");
    jdbc.update("UPDATE sys_param SET param_value = '0', updated_by = NULL WHERE param_key = 'TRANSFER_ENABLED'");
    assertSwitchRefused("  ", 400, "REASON_REQUIRED", "请填写修改原因");
    jdbc.update("UPDATE sys_param SET param_value = '1' WHERE param_key = 'TRANSFER_ENABLED'");
    openGate();
    long c = customer("10.00");
    openOrphan(c);
    long auditBefore = audits();
    assertThat(switches.update(false, "应急关划转", 9001L, SA, "127.0.0.1").enabled()).isFalse();
    assertThat(switchParam()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT action FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'TRANSFER_ENABLED' ORDER BY id DESC LIMIT 1",
        String.class)).isEqualTo("关闭划转");
    assertThat(audits()).isEqualTo(auditBefore + 1);
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE diff_type = 'RESTORE_ORPHAN_PAYOUT' AND customer_id = ?", c);
  }

  @Test
  @DisplayName("B7-2 互转第二腿：闸门为真时查到第一腿成交也不发第二腿（认领处统一拦），第二腿留在待发，MT5 0 次")
  void secondLegHeld() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    mt5.reveal(a);
    openGate();
    ops.resolveRound();
    List<Map<String, Object>> legs = children(v.parent().id());
    assertThat(legs).hasSize(2);
    assertThat(legs.get(1).get("status")).as("第二腿留在待发").isEqualTo("PENDING");
    assertThat(mt5.sendsTo(b)).as("假 MT5 对第二腿收到 0 次").isEmpty();
  }

  @Test
  @DisplayName("B7-2 划转定时任务：闸门为真 → 两条任务本轮都跳过（处理中不转不明；状态不明不查、不入账、不发第二腿）")
  void jobsSkipped() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View v = ops.submit(c, a, b, m("100.00"), rid());
    mt5.reveal(a);
    // 另一张互转：第一腿停在"处理中"、发出超过 30 秒（模拟发送后进程崩溃）
    mt5.next(a, ContractMt5Fake.Mode.UNKNOWN_EXECUTED);
    AccountTransferOps.View stuck = ops.submit(c, a, b, m("10.00"), rid());
    long stuckLeg = ((Number) children(stuck.parent().id()).get(0).get("id")).longValue();
    jdbc.update("UPDATE fund_tx SET status = 'PROCESSING', sent_at_utc = UTC_TIMESTAMP(3) - INTERVAL 5 MINUTE WHERE id = ?", stuckLeg);
    openGate();
    int sendsBefore = mt5.sendsTo(a, b).size();
    jobs.markStale();
    jobs.queryUnknown();
    List<Map<String, Object>> legs = children(v.parent().id());
    assertThat(legs).hasSize(1);
    assertThat(legs.get(0).get("status")).as("第一腿仍是状态不明").isEqualTo("UNKNOWN");
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, stuckLeg)).as("处理中没被转成不明").isEqualTo("PROCESSING");
    assertThat(mt5.sendsTo(a, b)).hasSize(sendsBefore);
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
  }

  private Reviewer staff(String name) {
    String email = "b72-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12) + "@example.test";
    jdbc.update("INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at)"
        + " SELECT ?, ?, ?, id, 'ACTIVE', ?, ? FROM role ORDER BY id LIMIT 1", email, email, name,
        "$2a$10$abcdefghijklmnopqrstuv", LocalDateTime.now());
    long id = jdbc.queryForObject("SELECT id FROM staff WHERE email_lc=?", Long.class, email);
    return new Reviewer(id, name, email, false, Set.of(Reviewer.VIEW_PERM, "ZJ-08"), null, "127.0.0.1");
  }

  @Test
  @DisplayName("B7-2 调账审批通过：闸门为真 → 已通过·等执行（APPROVED_WAITING），钱包不动、没有流水；确认后执行完成，原因仍是员工写的（后台 B3）")
  void adjustmentWaits() {
    long c = customer("1000.00");
    Reviewer f1 = staff("调账 F1");
    Reviewer f2 = staff("调账 F2");
    AdminContext ctx = new AdminContext(f1.staffId(), f1.name(), f1.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
    long id = adjustments.createForCustomer(ctx, c, AdjustmentOps.ADD, m("50.00"), AdjustmentOps.NORMAL, null, "恢复期调账");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type='ADJUSTMENT' AND ref_id=?", Long.class, String.valueOf(id));
    int ledgerBefore = ledger(c).size();
    openGate();
    tx(() -> {
      center.claim(f2, aid);
      center.approve(f2, aid);
      return null;
    });
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("APPROVED_WAITING");
    assertThat(jdbc.queryForObject("SELECT reviewed_by FROM fund_tx WHERE id = ?", Long.class, id)).isEqualTo(f2.staffId());
    assertWallet(c, "1000.00", "0.00", "1000.00", "0.00");
    assertThat(ledger(c)).as("没有新流水").hasSize(ledgerBefore);
    assertThat(jdbc.queryForObject("SELECT reason FROM fund_tx WHERE id = ?", String.class, id)).as("后台 B3：审批通过不覆盖员工写的原因").isEqualTo("恢复期调账");

    // 后台 B3（crm-batch-b#2）：确认后执行完成，原因列仍是员工写的；两句系统说明只进状态变更审计
    closeGate();
    assertThat(adjustmentService.executeWaiting(id)).isEqualTo(app.crm.funds.adjustment.AdjustmentService.Executed.DONE);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT reason FROM fund_tx WHERE id = ?", String.class, id)).isEqualTo("恢复期调账");
    assertThat(jdbc.queryForList("SELECT reason FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '资金单状态变更' ORDER BY id",
        String.class, String.valueOf(id))).containsExactly("调账审批通过；恢复数据待确认，确认后自动执行", "恢复数据确认后执行（审批已通过）");
  }

  @Autowired
  app.crm.funds.adjustment.AdjustmentService adjustmentService;

  @Autowired
  List<RestoreConversion> conversions;

  /** 跑一次转换（一个事务），返回这几张单的 restore_check；别的客户的行改回去 */
  Map<Long, String> convertAndRead(long customer, List<Long> ids) {
    Map<Long, Object[]> others = ScopedRestoreConversion.snapshotOthers(jdbc, customer);
    tx(() -> {
      ScopedRestoreConversion.convertAll(conversions);
      return null;
    });
    ScopedRestoreConversion.restoreOthers(jdbc, others);
    Map<Long, String> out = new java.util.HashMap<>();
    for (long id : ids) out.put(id, jdbc.queryForObject("SELECT restore_check FROM fund_tx WHERE id = ?", String.class, id));
    return out;
  }

  @Test
  @DisplayName("B7-2 #150 🟡④ 启动转换的划转口径：钱包→MT5、MT5→钱包、互转子单在 PENDING / PROCESSING / UNKNOWN / MANUAL / FAILED_VOID 打待核对；钱包→MT5 的 FAILED（钱还冻着等日对账，复审 🟡2）打、已解冻的不打；MT5→钱包、互转子单的 FAILED 和 DONE 不打；待审批调账打、已通过的不打；状态不改")
  void conversionMarksTransfersAndAdjustments() {
    long c = customer("1000.00");
    long a = account(c, "500.00", "300.00");
    long b = account(c, "0.00", "0.00");
    transfers.walletToMt5(c, a, m("10.00"), rid());
    transfers.mt5ToWallet(c, a, m("10.00"), rid());
    ops.submit(c, a, b, m("10.00"), rid());
    long w2m = jdbc.queryForObject("SELECT MAX(id) FROM fund_tx WHERE customer_id = ? AND type = 'WALLET_TO_MT5'", Long.class, c);
    long m2w = jdbc.queryForObject("SELECT MAX(id) FROM fund_tx WHERE customer_id = ? AND type = 'MT5_TO_WALLET'", Long.class, c);
    long child = jdbc.queryForObject("SELECT MAX(id) FROM fund_tx WHERE customer_id = ? AND type = 'TRANSFER_CHILD'", Long.class, c);
    Reviewer f1 = staff("转换调账 F1");
    AdminContext ctx = new AdminContext(f1.staffId(), f1.name(), f1.emailLc(), "fin", Set.of("ZJ-07"), "127.0.0.1", "x", false, "ALL");
    long adj = adjustments.createForCustomer(ctx, c, AdjustmentOps.ADD, m("5.00"), AdjustmentOps.NORMAL, null, "转换口径");
    long adjDone = adjustments.createForCustomer(ctx, c, AdjustmentOps.ADD, m("6.00"), AdjustmentOps.NORMAL, null, "转换口径·已结束");
    openGate();
    // 每个状态各跑一次（直接改状态：只核转换的条件；真实走到这些状态的路径在 TransferDbTest）
    for (String st : List.of("PENDING", "PROCESSING", "UNKNOWN", "MANUAL", "FAILED_VOID", "FAILED", "DONE")) {
      for (long id : List.of(w2m, m2w, child)) jdbc.update("UPDATE fund_tx SET status = ?, restore_check = 'NONE', unfrozen_at_utc = NULL WHERE id = ?", st, id);
      jdbc.update("UPDATE fund_tx SET status = 'PENDING', restore_check = 'NONE' WHERE id = ?", adj);
      jdbc.update("UPDATE fund_tx SET status = 'REJECTED', restore_check = 'NONE' WHERE id = ?", adjDone);
      Map<Long, String> got = convertAndRead(c, List.of(w2m, m2w, child, adj, adjDone));
      String want = List.of("DONE", "FAILED").contains(st) ? "NONE" : "PENDING_CHECK";
      assertThat(got.get(w2m)).as("钱包→MT5 " + st).isEqualTo("FAILED".equals(st) ? "PENDING_CHECK" : want);
      assertThat(got.get(m2w)).as("MT5→钱包 " + st).isEqualTo(want);
      assertThat(got.get(child)).as("互转子单 " + st).isEqualTo(want);
      assertThat(got.get(adj)).as("待审批调账").isEqualTo("PENDING_CHECK");
      assertThat(got.get(adjDone)).as("已结束的调账不打").isEqualTo("NONE");
      for (long id : List.of(w2m, m2w, child)) {
        assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, id)).as("划转状态不改 " + st).isEqualTo(st);
      }
    }
    // 钱包→MT5 FAILED 已被日对账解冻（unfrozen_at_utc 有值）：钱已落定，不打
    jdbc.update("UPDATE fund_tx SET status = 'FAILED', restore_check = 'NONE', unfrozen_at_utc = UTC_TIMESTAMP(3) WHERE id = ?", w2m);
    jdbc.update("UPDATE fund_tx SET status = 'DONE', restore_check = 'NONE' WHERE id IN (?, ?)", m2w, child);
    assertThat(convertAndRead(c, List.of(w2m)).get(w2m)).as("钱包→MT5 FAILED 已解冻").isEqualTo("NONE");
    // 收尾：改回终态，不给别的用例（划转定时任务）留下处理中的单
    for (long id : List.of(w2m, m2w, child)) jdbc.update("UPDATE fund_tx SET status = 'DONE', restore_check = 'NONE', unfrozen_at_utc = NULL WHERE id = ?", id);
    jdbc.update("UPDATE fund_tx SET status = 'REJECTED', restore_check = 'NONE' WHERE id IN (?, ?)", adj, adjDone);
    jdbc.update("UPDATE approval SET status = 'WITHDRAWN' WHERE type = 'ADJUSTMENT' AND ref_id IN (?, ?) AND status IN ('PENDING', 'CLAIMED')", String.valueOf(adj), String.valueOf(adjDone));
  }
}
