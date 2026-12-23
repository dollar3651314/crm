package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.funds.api.WithdrawalPayoutOps;
import app.crm.funds.api.WithdrawalSuspendOps;
import app.crm.payment.deposit.DepositAddressService;
import app.crm.payment.fake.FakeTopUp;
import app.crm.recon.internal.RestoreOrphanService;
import app.crm.restore.api.RestoreOrphans;
import app.crm.risk.api.Restrictions;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 第 7 批 B7-5：恢复点之后的孤儿差异（任务书 -4 B7-5；说明书 R-43-08；AC-43-06、AC-43-08、AC-43-13）。
 * 主流程：恢复（恢复点 06:00、恢复命令 08:00）→ 财务在恢复核对页导入 TopUP 付款清单 → 比对 [05:00, 现在]：库里有的不算、05:00 之前的不算、
 * 失败的不算，审核中的也算 → 孤儿差异 + 客户加"恢复后差异"限制（出金被拒、在途出金挂同名原因、出金开关打不开、确认放行条件不满足）→
 * 审核中那条出终态失败附 TopUP 记录标已处理、已付那条发起扣回调账 → 执行后限制由系统撤（另一条风控限制还在），出金开关能打开。
 * 只用假 TopUP（FakeTopUp 生成同格式的付款清单）；时间用可设定时钟。
 */
@org.springframework.test.context.TestPropertySource(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-restore-orphan")
class RestoreOrphanTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/funds/restore-check/orphans";
  static final String DIFFS = "/api/admin/recon/diffs";
  static final String TRON_ADDRESS = "Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv";
  static volatile Clock now = Clock.systemUTC();
  static final FakeTopUp TOPUP = new FakeTopUp("ro-key", "ro-secret", new Clock() {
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
    r.add("crm.payment.topup.key", () -> "ro-key");
    r.add("crm.payment.topup.secret", () -> "ro-secret");
  }

  @Autowired Customers customers;
  @Autowired WalletOps wallet;
  @Autowired Wallets wallets;
  @Autowired WithdrawalPayoutOps withdrawals;
  @Autowired WithdrawalSuspendOps suspends;
  @Autowired Restrictions restrictions;
  @Autowired RestoreOrphans orphans;
  @Autowired RestoreOrphanService orphanService;
  @Autowired DepositAddressService addresses;
  @Autowired app.crm.funds.transfer.TransferService transfers;
  @Autowired org.springframework.transaction.PlatformTransactionManager txm;

  Instant point;
  List<Map<String, Object>> switchRow;

  @BeforeEach
  void setUp() {
    now = clock;
    TOPUP.reset();
    switchRow = jdbc.queryForList("SELECT * FROM sys_param WHERE param_key = 'withdraw.enabled'");
    jdbc.update("DELETE FROM restore_state");
    // 别的用例留下的孤儿差异不算这个用例的（放行条件是全局的）：先标已处理
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT','RESTORE_ORPHAN_DEPOSIT','RESTORE_ORPHAN_DEAL')");
  }

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
    now = Clock.systemUTC();
    jdbc.update("DELETE FROM restore_state");
    jdbc.update("UPDATE recon_diff SET status='DONE' WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT','RESTORE_ORPHAN_DEPOSIT','RESTORE_ORPHAN_DEAL')");
    // 出金开关这一行改回开始时的样子（arch/SharedRowsGuard）
    jdbc.update("DELETE FROM sys_param WHERE param_key = 'withdraw.enabled'");
    for (Map<String, Object> r : switchRow) {
      jdbc.update("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES (?,?,?,?)", r.get("param_key"), r.get("param_value"),
          r.get("updated_at"), r.get("updated_by"));
    }
  }

  // ---------------------------------------------------------------- 造数据

  long customer(String amount) {
    String email = "b75-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE' WHERE id = ?", id);
    wallets.createBoth(id);
    if (new BigDecimal(amount).signum() > 0) {
      new TransactionTemplate(txm).executeWithoutResult(s -> wallet.credit(id, Wallets.MAIN, new BigDecimal(amount), null));
    }
    return id;
  }

  /** 这位客户以前在 crm 出过金到 TRON_ADDRESS（一张已完成的出金单）：孤儿付款认客户要 customer_id 和收款地址都对上（#161 🟡5） */
  void usedAddress(long c) {
    String tx = "WDR-HIST-" + System.nanoTime();
    LocalDateTime t = utc(clock.instant().minus(Duration.ofDays(3)));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, server_day, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'DONE', ?, 10.00, 'MAIN', 'TRC20', ?, ?, ?, ?)", tx, c, TRON_ADDRESS, t.toLocalDate(), t, t);
  }

  String no(long c) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, c);
  }

  /** 恢复：恢复点 = 现在 − 2 小时，恢复命令 = 现在，待确认 */
  void restore() {
    point = clock.instant().minus(Duration.ofHours(2));
    jdbc.update("INSERT INTO restore_state (id, pending, restored_at_utc, restore_point_utc) VALUES (1, 1, ?, ?)",
        Timestamp.valueOf(utc(clock.instant())), Timestamp.valueOf(utc(point)));
  }

  static LocalDateTime utc(Instant t) {
    return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
  }

  JsonNode importCsv(Who f, String file, String csv) throws Exception {
    return body(post(BASE + "/import", f, Map.of("fileName", file, "content", csv)).andExpect(status().isOk()));
  }

  long diffId(String refNo) {
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type LIKE 'RESTORE_ORPHAN_%' AND ref_no = ?", Long.class, refNo);
  }

  String diffStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, id);
  }

  boolean restricted(long c) {
    return restrictions.active(c, Restrictions.RESTORE_DIFF);
  }

  String setWithdrawSwitch(Who sa, boolean on) throws Exception {
    var r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/admin/settings/withdraw")
        .with(x -> {
          x.setRemoteAddr(OFFICE_IP);
          return x;
        }).cookie(sa.c()).contentType("application/json")
        .content("{\"enabled\":" + on + ",\"reason\":\"恢复后开关出金\"}")).andReturn().getResponse();
    return r.getStatus() + " " + r.getContentAsString();
  }

  /** F1 领取 → 发起扣回（主钱包，金额 = 付款金额）→ F2 领取、通过；返回调账单 id */
  long clawback(long c, long diff, String amount, Who f1, Who f2) throws Exception {
    post(DIFFS + "/" + diff + "/claim", f1).andExpect(status().isOk());
    long adj = body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT",
        "amount", new BigDecimal(amount), "source", "CLAWBACK", "reconDiffId", diff, "reason", "恢复后孤儿付款，扣回")).andExpect(status().isOk()))
        .get("id").asLong();
    assertThat(diffStatus(diff)).isEqualTo("WAITING_ADJUSTMENT");
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    return adj;
  }

  // ---------------------------------------------------------------- 主流程

  @Test
  @DisplayName("B7-5 主流程（AC-43-13、AC-43-06）：恢复点 06:00 → 从 05:00 起比：05:30 库里有的 W2 不算、04:30 的不算、失败的不算、06:20 已付的 X1 和 "
      + "07:40 审核中的 X2 都算 → 客户加恢复后差异限制（出金 409、在途出金挂同名原因、出金开关打不开、放行条件不满足）→ X2 附 TopUP 记录标已处理、"
      + "X1 扣回调账执行 → 系统撤限制和挂起原因（另一条风控限制还在、经办人系统、没有解除通知），出金开关能打开")
  void mainFlow() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View inCrm = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b75-" + System.nanoTime());
    restore();
    String cid = String.valueOf(c);
    FakeTopUp.Withdrawal w2 = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("50.00"), cid, inCrm.txNo(), "completed",
        point.minus(Duration.ofMinutes(30)));
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("70.00"), cid, "WDR-OLD-1", "completed", point.minus(Duration.ofMinutes(90)));
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("80.00"), cid, "WDR-LOST-F", "failed", point.plus(Duration.ofMinutes(10)));
    FakeTopUp.Withdrawal x1 = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("300.00"), cid, "WDR-LOST-1", "completed",
        point.plus(Duration.ofMinutes(20)));
    FakeTopUp.Withdrawal x2 = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("40.00"), cid, "WDR-LOST-2", "reviewing",
        point.plus(Duration.ofMinutes(100)));
    String csv = TOPUP.exportWithdrawalsCsv();
    assertThat(csv).startsWith("withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\n");

    long audit0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '导入恢复后付款清单' AND high_risk = 1");
    JsonNode r = importCsv(f1, "topup-payouts.csv", csv);
    assertThat(r.get("rows").asInt()).isEqualTo(5);
    assertThat(r.get("inWindow").asInt()).as("05:00 之后、不是失败的：W2、X1、X2").isEqualTo(3);
    assertThat(r.get("orphansNew").asInt()).as("W2 库里有，不算").isEqualTo(2);
    assertThat(count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'RESTORE_ORPHAN_PAYOUT' AND ref_no = ?", w2.no)).isZero();
    long d1 = diffId(x1.no);
    long d2 = diffId(x2.no);
    assertThat(jdbc.queryForObject("SELECT crm_amount FROM recon_diff WHERE id = ?", BigDecimal.class, d1)).isEqualByComparingTo("300.00");
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id = ?", Long.class, d2)).isEqualTo(c);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '导入恢复后付款清单' AND high_risk = 1")).isEqualTo(audit0 + 1);
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import WHERE file_name = 'topup-payouts.csv' AND content = ?", csv)).as("文件原文存下").isEqualTo(1);

    // 多拿了钱 → 恢复后差异限制
    assertThat(restricted(c)).isTrue();
    assertThat(suspends.activeReasons(inCrm.id())).as("在途（审批中）出金挂恢复后差异").contains(WithdrawalSuspendOps.RESTORE_DIFF);
    assertThat(orphans.unsettled()).containsExactly(d1, d2);
    assertThat(orphans.notDone()).containsExactly(d1, d2);
    JsonNode page = getOk(BASE, f1);
    assertThat(page.get("summary").get("unsettled").asInt()).isEqualTo(2);
    assertThat(page.get("diffs").get(0).get("blocking").asBoolean()).isTrue();
    // 风控另加一条限制出金：撤恢复后差异时不受影响
    post("/api/admin/risk/restrictions", sa, Map.of("customerNo", no(c), "type", "WITHDRAWAL", "reason", "风控另查", "confirm", true))
        .andExpect(status().isOk());

    // 出金开关打不开
    assertThat(setWithdrawSwitch(sa, false)).as("关开关不拦").startsWith("200");
    long a0 = count("SELECT COUNT(*) FROM audit_log");
    assertThat(setWithdrawSwitch(sa, true)).startsWith("409").contains("RESTORE_ORPHANS_OPEN").contains("还有 2 条恢复后孤儿差异未处理");
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(a0);
    assertThat(jdbc.queryForObject("SELECT param_value FROM sys_param WHERE param_key = 'withdraw.enabled'", String.class)).as("开关没打开").isEqualTo("false");

    // #161 🔴3：已付的 X1、审核中的 X2 都不能一个人附记录标已处理（已付只能扣回调账，双人审批）
    post(DIFFS + "/" + d1 + "/claim", f1).andExpect(status().isOk());
    long au1 = count("SELECT COUNT(*) FROM audit_log");
    post(DIFFS + "/" + d1 + "/close", f1, Map.of("reason", "想直接标")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au1);
    assertThat(diffStatus(d1)).isEqualTo("PROCESSING");
    post(DIFFS + "/" + d1 + "/release", f1).andExpect(status().isOk());
    post(DIFFS + "/" + d2 + "/claim", f1).andExpect(status().isOk());
    long au2 = count("SELECT COUNT(*) FROM audit_log");
    post(DIFFS + "/" + d2 + "/close", f1, Map.of("reason", "还在审核")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("被拒不记审计").isEqualTo(au2);
    assertThat(diffStatus(d1)).isEqualTo("OPEN");
    assertThat(diffStatus(d2)).isEqualTo("PROCESSING");
    // X2：TopUP 出了终态（审核拒绝）→ 再导入一次清单，记下的 TopUP 状态变成 rejected（不新记差异）→ 才能附 TopUP 记录标已处理
    x2.status = "rejected";
    JsonNode again = importCsv(f1, "topup-payouts-2.csv", TOPUP.exportWithdrawalsCsv());
    assertThat(again.get("orphansNew").asInt()).isZero();
    assertThat(jdbc.queryForObject("SELECT party_status FROM recon_diff WHERE id = ?", String.class, d2)).isEqualTo("rejected");
    post(DIFFS + "/" + d2 + "/close", f1, Map.of("reason", "TopUP 记录 " + x2.no + " 已审核拒绝（截图 x2.png）")).andExpect(status().isOk());
    assertThat(diffStatus(d2)).isEqualTo("DONE");
    assertThat(restricted(c)).as("X1 还没处理完，限制留着").isTrue();

    // X1：恢复确认之后（pending = 0）扣回调账审批通过当场执行 → 差异已处理 → 系统撤限制
    jdbc.update("UPDATE restore_state SET pending = 0");
    long adj = clawback(c, d1, "300.00", f1, f2);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("DONE");
    assertThat(diffStatus(d1)).isEqualTo("DONE");
    assertThat(wallet.read(c, Wallets.MAIN).balance()).as("扣回 300（在途出金 50 冻着）").isEqualByComparingTo("700.00");
    assertThat(restricted(c)).as("孤儿差异全部处理完，系统撤").isFalse();
    assertThat(restrictions.active(c, Restrictions.WITHDRAWAL)).as("另一条风控限制还在").isTrue();
    Map<String, Object> rel = jdbc.queryForMap("SELECT released_by_type, released_by_name FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c);
    assertThat(rel.get("released_by_type")).isEqualTo("SYSTEM");
    assertThat(suspends.activeReasons(inCrm.id())).as("同名挂起原因撤了、风控那条还在").doesNotContain(WithdrawalSuspendOps.RESTORE_DIFF)
        .contains(WithdrawalSuspendOps.RISK);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM' AND object_id IN"
        + " (SELECT CAST(id AS CHAR) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF')", c)).isEqualTo(1);
    assertThat(orphans.unsettled()).isEmpty();
    assertThat(orphans.notDone()).isEmpty();
    assertThat(setWithdrawSwitch(sa, true)).startsWith("200");
  }

  @Test
  @DisplayName("B7-5 恢复待确认期间扣回调账审批通过 → 已通过·等执行：放行条件满足（不在未了结里）、确认后最先执行的那组有它；差异没处理完，限制和出金开关照旧")
  void waitingAdjustmentReleases() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("200.00"), String.valueOf(c), "WDR-LOST-W", "completed",
        point.plus(Duration.ofMinutes(5)));
    importCsv(f1, "p.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    long adj = clawback(c, d, "200.00", f1, f2);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("APPROVED_WAITING");
    assertThat(diffStatus(d)).isEqualTo("WAITING_ADJUSTMENT");
    assertThat(orphans.unsettled()).as("挂上已通过·等执行的调账 = 放行").isEmpty();
    assertThat(orphans.adjustmentsToRun()).containsExactly(adj);
    assertThat(orphans.notDone()).containsExactly(d);
    RestoreOrphans.Summary s = orphans.summary();
    assertThat(s.waitingAdjustment()).isEqualTo(1);
    assertThat(s.unsettled()).isZero();
    assertThat(wallet.read(c, Wallets.MAIN).balance()).as("等执行，钱不动、不记欠款").isEqualByComparingTo("1000.00");
    assertThat(restricted(c)).isTrue();
    assertThat(setWithdrawSwitch(sa, false)).startsWith("200");
    assertThat(setWithdrawSwitch(sa, true)).startsWith("409").contains("RESTORE_ORPHANS_OPEN");
    assertThat(setWithdrawSwitch(sa, false)).startsWith("200");
  }

  // ---------------------------------------------------------------- 反例 / 细节

  @Test
  @DisplayName("B7-5 同一个文件导入两次：差异不重复（seen_count = 2）、导入记录两行；客户对不上的（customer_id 空、地址没人用过）只记差异、不加限制、同样挡确认")
  void reimportAndUnknownCustomer() throws Exception {
    Who f1 = who("fn", "财务F1");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000001", new BigDecimal("10.00"), "", "", "processing",
        point.plus(Duration.ofMinutes(1)));
    String csv = TOPUP.exportWithdrawalsCsv();
    long imports0 = count("SELECT COUNT(*) FROM restore_orphan_import");
    assertThat(importCsv(f1, "a.csv", csv).get("orphansNew").asInt()).isEqualTo(1);
    JsonNode again = importCsv(f1, "a.csv", csv);
    assertThat(again.get("orphansNew").asInt()).isZero();
    assertThat(again.get("orphansSeen").asInt()).isEqualTo(1);
    long d = diffId(x.no);
    assertThat(jdbc.queryForObject("SELECT seen_count FROM recon_diff WHERE id = ?", Integer.class, d)).isEqualTo(2);
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0 + 2);
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id = ?", Long.class, d)).isNull();
    assertThat(orphans.unsettled()).containsExactly(d);
  }

  @Test
  @DisplayName("B7-5 格式不对整份拒绝（缺列、金额不是数字、时间没时区、提现号重复）→ 400 带行号；不记导入、不记差异、不加限制、不记审计；没有恢复记录 → 409")
  void badFileRejected() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("10.00");
    long imports0 = count("SELECT COUNT(*) FROM restore_orphan_import");
    long diffs0 = count("SELECT COUNT(*) FROM recon_diff");
    long audit0 = count("SELECT COUNT(*) FROM audit_log");
    post(BASE + "/import", f1, Map.of("fileName", "a.csv", "content", "withdrawal_no,amount\nWD-1,1\n")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESTORE_NONE"));
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audit0);
    restore();
    String head = "withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\n";
    String at = point.plus(Duration.ofMinutes(1)).toString();
    for (String bad : List.of("withdrawal_no,amount\nWD-1,1\n",
        head + "WD-1,R,," + c + ",tron,T1,abc,completed," + at + "\n",
        head + "WD-1,R," + c + ",tron,T1,10.00,completed,2026-12-09 06:01:00\n",
        head + "WD-1,R," + c + ",tron,T1,10.00,completed," + at + "\nWD-1,R," + c + ",tron,T1,10.00,completed," + at + "\n")) {
      post(BASE + "/import", f1, Map.of("fileName", "bad.csv", "content", bad)).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("IMPORT_FORMAT"));
    }
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0);
    assertThat(count("SELECT COUNT(*) FROM recon_diff")).isEqualTo(diffs0);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audit0);
    assertThat(restricted(c)).isFalse();
  }

  @Test
  @DisplayName("B7-5 有恢复后差异限制：门户出金提交 409 WITHDRAW_RESTRICTED、划转 409 RESTORE_DIFF，都不建单不冻结；风控按限制出金的路径解除 → 409（撤不掉，只能系统撤）")
  void restrictionBlocks() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("20.00"), String.valueOf(c), "WDR-LOST-R", "completed", point.plus(Duration.ofMinutes(3)));
    importCsv(f1, "r.csv", TOPUP.exportWithdrawalsCsv());
    assertThat(restricted(c)).isTrue();
    jdbc.update("DELETE FROM restore_state"); // 闸门开着也拦（限制和恢复暂停是两回事）
    long fx0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW'", c);
    try {
      withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("50.00"), "b75-" + System.nanoTime());
      org.junit.jupiter.api.Assertions.fail("应当被拒");
    } catch (app.crm.common.error.BizException e) {
      assertThat(e.code()).isEqualTo("WITHDRAW_RESTRICTED");
    }
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW'", c)).isEqualTo(fx0);
    assertThat(wallet.read(c, Wallets.MAIN).frozen()).isEqualByComparingTo("0.00");
    // 划转（钱包 → MT5）提交第一句就拦：不看账号、不建单
    try {
      transfers.walletToMt5(c, 1L, new BigDecimal("10.00"), "b75-t-" + System.nanoTime());
      org.junit.jupiter.api.Assertions.fail("应当被拒");
    } catch (app.crm.common.error.BizException e) {
      assertThat(e.code()).isEqualTo("RESTORE_DIFF");
    }
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'WALLET_TO_MT5'", c)).isZero();
    long rid = jdbc.queryForObject("SELECT id FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF' AND status = 'ACTIVE'", Long.class, c);
    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制'");
    var res = post("/api/admin/risk/restrictions/" + rid + "/release", sa, Map.of("reason", "想撤", "confirm", true)).andReturn().getResponse();
    assertThat(res.getStatus()).as(res.getContentAsString()).isIn(403, 404, 409);
    assertThat(restricted(c)).as("撤不掉").isTrue();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制'")).isEqualTo(a0);
  }

  @Test
  @DisplayName("B7-5 同一客户两条孤儿差异：处理完第一条不撤、处理完第二条撤一次（审计一条，经办人系统）")
  void liftOnceAfterLast() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-L-A", "reviewing",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("2.00"), String.valueOf(c), "WDR-L-B", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    importCsv(f1, "l.csv", TOPUP.exportWithdrawalsCsv());
    a.status = "closed"; // 审核中的两笔后来都出了终态（关闭 / 失败）→ 再导入一次，才能附记录标已处理（#161 🔴3）
    b.status = "failed";
    importCsv(f1, "l2.csv", TOPUP.exportWithdrawalsCsv());
    long da = diffId(a.no);
    long db = diffId(b.no);
    post(DIFFS + "/" + da + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + da + "/close", f1, Map.of("reason", "TopUP 记录 " + a.no + " 已关闭")).andExpect(status().isOk());
    assertThat(restricted(c)).isTrue();
    post(DIFFS + "/" + db + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + db + "/close", f1, Map.of("reason", "TopUP 记录 " + b.no + " 已关闭")).andExpect(status().isOk());
    assertThat(restricted(c)).isFalse();
    long rel = count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM' AND object_id IN"
        + " (SELECT CAST(id AS CHAR) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF')", c);
    assertThat(rel).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-5 两条差异的提交后检查同时跑、都看到全部处理完（闸门锁住客户行，两个都排上队再放）→ 只撤一次：一条解除审计、限制只改一次、挂起原因撤掉")
  void liftRaceOnce() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), "b75-" + System.nanoTime());
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-R-A", "completed",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("2.00"), String.valueOf(c), "WDR-R-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    importCsv(f1, "race.csv", TOPUP.exportWithdrawalsCsv());
    long da = diffId(a.no);
    long db = diffId(b.no);
    assertThat(suspends.activeReasons(w.id())).contains(WithdrawalSuspendOps.RESTORE_DIFF);
    // 两条都已处理（两个事务都已提交），两边的提交后检查同时跑
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE id IN (?, ?)", da, db);
    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'");
    List<Res> rs = race("SELECT id FROM customer WHERE id = ? FOR UPDATE", c, () -> {
      orphanService.onSettled(newSettled(da));
      return null;
    }, () -> {
      orphanService.onSettled(newSettled(db));
      return null;
    });
    assertThat(rs).extracting(Res::code).containsExactly("OK", "OK");
    assertThat(restricted(c)).isFalse();
    assertThat(count("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c)).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'")).as("只撤一次").isEqualTo(a0 + 1);
    assertThat(suspends.activeReasons(w.id())).doesNotContain(WithdrawalSuspendOps.RESTORE_DIFF);
    // 已经撤了再撤：改不到 → 回 false、不报错、不多记审计（条件更新只撤还在的）
    Boolean again = new TransactionTemplate(txm).execute(s -> restrictions.releaseBySystem(c, Restrictions.RESTORE_DIFF, "再撤一次"));
    assertThat(again).isFalse();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'")).isEqualTo(a0 + 1);
  }

  static app.crm.recon.internal.RestoreOrphanSettled newSettled(long id) {
    return new app.crm.recon.internal.RestoreOrphanSettled(id);
  }

  @Test
  @DisplayName("B7-5（AC-43-08）比对到账：恢复点之后 TopUP 到账、库里没有入金单 → 孤儿入金差异（不加限制、挡确认）→ 领取后补单入账了结")
  void orphanDeposit() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("0.00");
    addresses.address(c, "TRC20");
    String addr = jdbc.queryForObject("SELECT address FROM deposit_address WHERE customer_id = ? AND chain = 'TRC20'", String.class, c);
    restore();
    TOPUP.dropNextCallbacks.set(1);
    TOPUP.deposit("tron", addr, "25.5");
    TOPUP.lost.clear();
    String depositId = String.valueOf(TOPUP.deposits.get(TOPUP.deposits.size() - 1).id());
    JsonNode r = body(post(BASE + "/scan-arrivals", f1).andExpect(status().isOk()));
    assertThat(r.get("orphansNew").asInt()).isGreaterThanOrEqualTo(1);
    long d = diffId(depositId);
    assertThat(restricted(c)).as("少拿钱的不加限制").isFalse();
    assertThat(orphans.unsettled()).contains(d);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + d + "/makeup", f1).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
    assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("25.50");
    assertThat(orphans.unsettled()).doesNotContain(d);
  }

  // ---------------------------------------------------------------- #161 审查跟进（B7-5#2）

  /** 差异页上这条（按单号搜）能点的按钮 */
  String rowActions(String refNo, Who by) throws Exception {
    JsonNode items = getOk(DIFFS + "?q=" + refNo, by).get("items");
    assertThat(items.size()).as("按单号搜到这一条").isEqualTo(1);
    return items.get(0).get("actions").toString();
  }

  /** 另一条连接拿住客户行锁做 gateWork（不提交），work 在池里跑、排上锁等待后提交闸门；返回 work 的结果（Res） */
  Res gateThenCommit(long c, java.sql.Connection gate, String gateWork, List<?> args, java.util.concurrent.Callable<?> work) throws Exception {
    gate.setAutoCommit(false);
    try (java.sql.PreparedStatement ps = gate.prepareStatement("SELECT id FROM customer WHERE id = ? FOR UPDATE")) {
      ps.setLong(1, c);
      ps.execute();
    }
    try (java.sql.PreparedStatement ps = gate.prepareStatement(gateWork)) {
      for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
      ps.execute();
    }
    java.util.concurrent.Future<?> f = pool.submit(work);
    awaitQueued(1, "排在客户行锁后面");
    assertThat(f.isDone()).as("闸门没放开时应该在等客户行锁").isFalse();
    gate.commit();
    return res(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("B7-5 #161 🔴2 导入先：导入拿着客户行锁记下新的孤儿付款 B（还没提交），A 处理完的撤限制排在后面 → 锁后再数看到 B，不撤（限制还是那一条、没有系统解除）")
  void importFirstThenLift() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-G1-A", "completed",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("500.00"), String.valueOf(c), "WDR-G1-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    importCsv(f1, "g1.csv", TOPUP.exportWithdrawalsCsv());
    long da = diffId(a.no);
    long db = diffId(b.no);
    assertThat(restricted(c)).isTrue();
    // A 已处理；B 当作"还没记"（DONE），闸门那条连接里把它记成 OPEN——等于导入拿着客户行锁正在记 B
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE id IN (?, ?)", da, db);
    long rel0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'");
    Res r;
    try (java.sql.Connection gate = dataSource.getConnection()) {
      r = gateThenCommit(c, gate, "UPDATE recon_diff SET status = 'OPEN' WHERE id = ?", List.of(db), () -> {
        orphanService.onSettled(newSettled(da));
        return null;
      });
    }
    assertThat(r.code()).isEqualTo("OK");
    assertThat(diffStatus(db)).isEqualTo("OPEN");
    assertThat(restricted(c)).as("B 还没处理，限制不能撤").isTrue();
    assertThat(count("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c)).as("一直是那一条（没撤过再加）").isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'")).isEqualTo(rel0);
  }

  @Test
  @DisplayName("B7-5 #161 🔴2 撤限制先：撤限制拿着客户行锁、已撤（还没提交），同时再次导入看到 B 还没处理 → 导入锁后再数、看到限制已撤，重新加上（不会 B OPEN、限制没了）")
  void liftFirstThenImport() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("500.00"), String.valueOf(c), "WDR-G2-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    String csv = TOPUP.exportWithdrawalsCsv();
    importCsv(f1, "g2.csv", csv);
    long db = diffId(b.no);
    assertThat(restricted(c)).isTrue();
    long rid = jdbc.queryForObject("SELECT id FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF' AND status = 'ACTIVE'", Long.class, c);
    Res r;
    try (java.sql.Connection gate = dataSource.getConnection()) {
      r = gateThenCommit(c, gate, "UPDATE restriction SET status = 'RELEASED', released_by_type = 'SYSTEM', released_by_name = '系统' WHERE id = ?",
          List.of(rid), () -> post(BASE + "/import", f1, Map.of("fileName", "g2-again.csv", "content", csv)).andReturn());
    }
    assertThat(r.code()).isEqualTo("OK");
    assertThat(diffStatus(db)).isEqualTo("OPEN");
    assertThat(restricted(c)).as("B 还没处理：导入锁后看到限制已撤，重新加上").isTrue();
    assertThat(count("SELECT COUNT(*) FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF'", c)).isEqualTo(2);
  }

  @Test
  @DisplayName("B7-5 #161 🔴3 已付的孤儿付款：领取后标已处理 409 DIFF_METHOD（不改状态、不记审计、限制还在），按钮只有扣回；审核中的再导入成 closed 后才有标已处理")
  void paidOrphanCannotClose() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("30.00"), String.valueOf(c), "WDR-P-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    FakeTopUp.Withdrawal y = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("40.00"), String.valueOf(c), "WDR-P-2", "reviewing",
        point.plus(Duration.ofMinutes(4)));
    importCsv(f1, "p.csv", TOPUP.exportWithdrawalsCsv());
    long dx = diffId(x.no);
    long dy = diffId(y.no);
    post(DIFFS + "/" + dx + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + dy + "/claim", f1).andExpect(status().isOk());
    long a0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '核实后标已处理对账差异'");
    post(DIFFS + "/" + dx + "/close", f1, Map.of("reason", "已付想直接标")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    post(DIFFS + "/" + dy + "/close", f1, Map.of("reason", "审核中想直接标")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(diffStatus(dx)).isEqualTo("PROCESSING");
    assertThat(diffStatus(dy)).isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '核实后标已处理对账差异'")).isEqualTo(a0);
    assertThat(restricted(c)).isTrue();
    assertThat(rowActions(x.no, f1)).contains("clawback").doesNotContain("close");
    assertThat(rowActions(y.no, f1)).doesNotContain("close");
    // 已付的就算之后清单里变成 closed 也不认（已付 → 没付不会发生；只认审核中的那笔）——这里只验审核中那笔：变 closed 后能标
    y.status = "closed";
    importCsv(f1, "p2.csv", TOPUP.exportWithdrawalsCsv());
    assertThat(jdbc.queryForObject("SELECT party_status FROM recon_diff WHERE id = ?", String.class, dy)).isEqualTo("closed");
    assertThat(jdbc.queryForObject("SELECT party_status FROM recon_diff WHERE id = ?", String.class, dx)).isEqualTo("completed");
    assertThat(rowActions(y.no, f1)).contains("close");
    post(DIFFS + "/" + dy + "/close", f1, Map.of("reason", "TopUP 记录 " + y.no + " 已关闭")).andExpect(status().isOk());
    assertThat(diffStatus(dy)).isEqualTo("DONE");
    assertThat(restricted(c)).as("已付的 X 还没扣回").isTrue();
  }

  @Test
  @DisplayName("B7-5 #161 🟡1 兜底重算：孤儿差异已全部处理、限制却还挂着（提交后撤限制那一步没做成）→ 打开核对页时系统补撤一次，再打开不重复撤")
  void reconcileLiftsOnPage() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("5.00"), String.valueOf(c), "WDR-F-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(f1, "f.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    assertThat(restricted(c)).isTrue();
    getOk(BASE, f1);
    assertThat(restricted(c)).as("差异还没处理，打开核对页不撤").isTrue();
    jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE id = ?", d); // 已处理、但提交后那一步没跑（崩了）
    assertThat(restricted(c)).isTrue();
    long rel0 = count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'");
    getOk(BASE, f1);
    assertThat(restricted(c)).as("兜底补撤").isFalse();
    getOk(BASE, f1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '解除限制' AND actor_type = 'SYSTEM'")).as("只撤一次").isEqualTo(rel0 + 1);
  }

  @Test
  @DisplayName("B7-5 #161 🟡2 孤儿付款扣回只许主钱包、金额必须等于付款额：佣金钱包 400 DIFF_WALLET、金额不等 400 DIFF_AMOUNT（不建调账单、差异还是处理中）")
  void clawbackWalletAndAmount() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("60.00"), String.valueOf(c), "WDR-C-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(f1, "c.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "COMMISSION", "direction", "SUBTRACT", "amount", new BigDecimal("60.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_WALLET"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("59.99"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).isEqualTo(adj0);
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
  }

  @Test
  @DisplayName("B7-5 #161 🟡5 customer_id 是库里的客户、但他没出过金到这个地址 → 记差异、客户留空、说明写待人工；不加限制、不能扣回；核实后可附记录标已处理")
  void customerIdWithoutAddressIsManual() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("1000.00");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("70.00"), String.valueOf(c), "WDR-M-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(f1, "m.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    Map<String, Object> row = jdbc.queryForMap("SELECT customer_id, detail FROM recon_diff WHERE id = ?", d);
    assertThat(row.get("customer_id")).isNull();
    assertThat((String) row.get("detail")).contains("待人工").contains("没出过金到这个地址");
    assertThat(restricted(c)).as("对不上不限制").isFalse();
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("70.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().isBadRequest());
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).as("不能扣").isEqualTo(adj0);
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "核实：不是本公司客户的付款（截图 m.png）")).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
  }
}
