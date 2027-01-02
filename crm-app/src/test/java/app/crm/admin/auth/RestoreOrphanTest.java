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
  static final String TRON_ADDRESS = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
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
    JsonNode r = importCsv(imp, "topup-payouts.csv", csv);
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
    assertThat(setWithdrawSwitch(sa, true)).startsWith("409").contains("RESTORE_ORPHANS_OPEN").contains("还有 2 条恢复后孤儿差异未处理")
        .contains("\"reason\":\"WITHDRAW\""); // #167 复审 🟡1：后台按 reason 取出金开关的文案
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
    JsonNode again = importCsv(imp, "topup-payouts-2.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    Who f2 = who("fn", "财务F2");
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("200.00"), String.valueOf(c), "WDR-LOST-W", "completed",
        point.plus(Duration.ofMinutes(5)));
    importCsv(imp, "p.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000001", new BigDecimal("10.00"), "", "", "processing",
        point.plus(Duration.ofMinutes(1)));
    String csv = TOPUP.exportWithdrawalsCsv();
    long imports0 = count("SELECT COUNT(*) FROM restore_orphan_import");
    assertThat(importCsv(imp, "a.csv", csv).get("orphansNew").asInt()).isEqualTo(1);
    JsonNode again = importCsv(imp, "a.csv", csv);
    assertThat(again.get("orphansNew").asInt()).isZero();
    assertThat(again.get("orphansSeen").asInt()).isEqualTo(1);
    long d = diffId(x.no);
    assertThat(jdbc.queryForObject("SELECT seen_count FROM recon_diff WHERE id = ?", Integer.class, d)).isEqualTo(2);
    // crm-a-batch#3#3：记导入人、写 TopUP 状态按唯一键找到的是这一行（server_day 带对了）
    assertThat(jdbc.queryForMap("SELECT recorded_by, party_status_by FROM recon_diff WHERE id = ?", d).values().stream().map(v -> ((Number) v).longValue()).toList())
        .containsExactly(imp.id(), imp.id());
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0 + 2);
    assertThat(jdbc.queryForObject("SELECT customer_id FROM recon_diff WHERE id = ?", Long.class, d)).isNull();
    assertThat(orphans.unsettled()).containsExactly(d);
  }

  @Test
  @DisplayName("B7-5 格式不对整份拒绝（缺列、金额不是数字、时间没时区、提现号重复）→ 400 带行号；不记导入、不记差异、不加限制、不记审计；没有恢复记录 → 409")
  void badFileRejected() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("10.00");
    long imports0 = count("SELECT COUNT(*) FROM restore_orphan_import");
    long diffs0 = count("SELECT COUNT(*) FROM recon_diff");
    long audit0 = count("SELECT COUNT(*) FROM audit_log");
    post(BASE + "/import", imp, Map.of("fileName", "a.csv", "content", "withdrawal_no,amount\nWD-1,1\n")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESTORE_NONE"));
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audit0);
    restore();
    String head = "withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at\n";
    String at = point.plus(Duration.ofMinutes(1)).toString();
    // 第 7 批 B7-5 ⑧（crm-batch-b#5）：带 reason 和行号，后台按 reason 取中英文案
    for (String[] bad : List.of(new String[] {"withdrawal_no,amount\nWD-1,1\n", "HEADER", "1"},
        new String[] {head + "WD-1,R,," + c + ",tron,T1,abc,completed," + at + "\n", "AMOUNT_NAN", "2"},
        new String[] {head + "WD-1,R," + c + ",tron,T1,10.00,completed,2026-12-09 06:01:00\n", "TIME", "2"},
        new String[] {head + "WD-1,R," + c + ",tron,T1,10.00,completed," + at + "\nWD-1,R," + c + ",tron,T1,10.00,completed," + at + "\n", "DUP", "3"})) {
      post(BASE + "/import", imp, Map.of("fileName", "bad.csv", "content", bad[0])).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("IMPORT_FORMAT")).andExpect(jsonPath("$.reason").value(bad[1]))
          .andExpect(jsonPath("$.line").value(Integer.parseInt(bad[2])));
    }
    // 文案里要填的参数：HEADER 带缺的列和全部列，DUP 带重复的提现号
    post(BASE + "/import", imp, Map.of("fileName", "bad.csv", "content", "withdrawal_no,amount\nWD-1,1\n")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.column").value("merchant_ref"))
        .andExpect(jsonPath("$.columns").value("withdrawal_no,merchant_ref,customer_id,chain,to_address,amount,status,created_at"));
    post(BASE + "/import", imp, Map.of("fileName", "bad.csv", "content",
        head + "WD-9,R," + c + ",tron,T1,10.00,completed," + at + "\nWD-9,R," + c + ",tron,T1,10.00,completed," + at + "\n"))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.no").value("WD-9"));
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports0);
    assertThat(count("SELECT COUNT(*) FROM recon_diff")).isEqualTo(diffs0);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audit0);
    assertThat(restricted(c)).isFalse();
  }

  @Test
  @DisplayName("B7-5 有恢复后差异限制：门户出金提交 409 WITHDRAW_RESTRICTED、划转 409 RESTORE_DIFF，都不建单不冻结；风控按限制出金的路径解除 → 409（撤不掉，只能系统撤）")
  void restrictionBlocks() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("20.00"), String.valueOf(c), "WDR-LOST-R", "completed", point.plus(Duration.ofMinutes(3)));
    importCsv(imp, "r.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-L-A", "reviewing",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("2.00"), String.valueOf(c), "WDR-L-B", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    importCsv(imp, "l.csv", TOPUP.exportWithdrawalsCsv());
    a.status = "closed"; // 审核中的两笔后来都出了终态（关闭 / 失败）→ 再导入一次，才能附记录标已处理（#161 🔴3）
    b.status = "failed";
    importCsv(imp, "l2.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    WithdrawalPayoutOps.View w = withdrawals.submit(c, "TRC20", TRON_ADDRESS, new BigDecimal("10.00"), "b75-" + System.nanoTime());
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-R-A", "completed",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("2.00"), String.valueOf(c), "WDR-R-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    importCsv(imp, "race.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal a = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("1.00"), String.valueOf(c), "WDR-G1-A", "completed",
        point.plus(Duration.ofMinutes(1)));
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("500.00"), String.valueOf(c), "WDR-G1-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    importCsv(imp, "g1.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal b = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("500.00"), String.valueOf(c), "WDR-G2-B", "completed",
        point.plus(Duration.ofMinutes(2)));
    String csv = TOPUP.exportWithdrawalsCsv();
    importCsv(imp, "g2.csv", csv);
    long db = diffId(b.no);
    assertThat(restricted(c)).isTrue();
    long rid = jdbc.queryForObject("SELECT id FROM restriction WHERE customer_id = ? AND type = 'RESTORE_DIFF' AND status = 'ACTIVE'", Long.class, c);
    Res r;
    try (java.sql.Connection gate = dataSource.getConnection()) {
      r = gateThenCommit(c, gate, "UPDATE restriction SET status = 'RELEASED', released_by_type = 'SYSTEM', released_by_name = '系统' WHERE id = ?",
          List.of(rid), () -> post(BASE + "/import", imp, Map.of("fileName", "g2-again.csv", "content", csv)).andReturn());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("30.00"), String.valueOf(c), "WDR-P-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    FakeTopUp.Withdrawal y = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("40.00"), String.valueOf(c), "WDR-P-2", "reviewing",
        point.plus(Duration.ofMinutes(4)));
    importCsv(imp, "p.csv", TOPUP.exportWithdrawalsCsv());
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
    importCsv(imp, "p2.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("5.00"), String.valueOf(c), "WDR-F-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(imp, "f.csv", TOPUP.exportWithdrawalsCsv());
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
    Who imp = who("fn", "财务导入"); // 导入清单的人不能处理同一条孤儿付款（#161 复审）
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("60.00"), String.valueOf(c), "WDR-C-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(imp, "c.csv", TOPUP.exportWithdrawalsCsv());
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
  @DisplayName("B7-5 #161 复审 🔴4 customer_id 是库里的客户、但他没出过金到这个地址 → 照样按这位客户加限制（宁可多限制），说明写扣回前人工确认；已付的不能标已处理，只能扣回了结")
  void customerIdWithoutAddressRestricts() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who imp = who("fn", "财务导入");
    long c = customer("1000.00");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("70.00"), String.valueOf(c), "WDR-M-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    // crm-a-batch#3（#161 审查 🟡7）：记差异、导入记录、审计在一个事务里——写导入记录时出错（触发器模拟），差异、TopUP 状态、限制、审计都不留，再导一次照常
    long au = count("SELECT COUNT(*) FROM audit_log");
    long imports = count("SELECT COUNT(*) FROM restore_orphan_import");
    try (java.sql.Connection m = app.crm.arch.TestRows.connectMigrate(); java.sql.Statement st = m.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS trg_a3_import_fail");
      st.execute("CREATE TRIGGER trg_a3_import_fail BEFORE INSERT ON restore_orphan_import FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'a3 probe'");
      try {
        int st0 = post(BASE + "/import", imp, Map.of("fileName", "m-fail.csv", "content", TOPUP.exportWithdrawalsCsv())).andReturn().getResponse().getStatus();
        assertThat(st0).as("写导入记录出错 → 整个导入失败").isGreaterThanOrEqualTo(500);
      } finally {
        st.execute("DROP TRIGGER IF EXISTS trg_a3_import_fail");
      }
    }
    assertThat(count("SELECT COUNT(*) FROM recon_diff WHERE diff_type LIKE 'RESTORE_ORPHAN_%' AND ref_no = ?", x.no)).as("差异没留下半截").isZero();
    assertThat(count("SELECT COUNT(*) FROM restore_orphan_import")).isEqualTo(imports);
    assertThat(count("SELECT COUNT(*) FROM audit_log")).as("没有审计").isEqualTo(au);
    assertThat(restricted(c)).as("没加限制").isFalse();
    importCsv(imp, "m.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    Map<String, Object> row = jdbc.queryForMap("SELECT customer_id, detail FROM recon_diff WHERE id = ?", d);
    assertThat(((Number) row.get("customer_id")).longValue()).isEqualTo(c);
    assertThat((String) row.get("detail")).contains("扣回前人工确认").contains("没出过金到这个地址");
    assertThat(restricted(c)).as("customer_id 对得上就限制").isTrue();
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "想直接标")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    post(DIFFS + "/" + d + "/release", f1).andExpect(status().isOk());
    jdbc.update("UPDATE restore_state SET pending = 0");
    clawback(c, d, "70.00", f1, f2);
    assertThat(diffStatus(d)).isEqualTo("DONE");
    assertThat(restricted(c)).isFalse();
  }

  @Test
  @DisplayName("B7-5 #161 复审：真认不出客户（customer_id 空）的孤儿付款——F1 标已处理只是提交复核（等复核、挡确认），F1 自己审 403，F2 通过才已处理")
  void unknownCustomerCloseNeedsSecondPerson() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who imp = who("fn", "财务导入");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000002", new BigDecimal("15.00"), "", "", "completed",
        point.plus(Duration.ofMinutes(1)));
    importCsv(imp, "u.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    assertThat((String) jdbc.queryForObject("SELECT detail FROM recon_diff WHERE id = ?", String.class, d)).contains("认不出客户");
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    JsonNode r = body(post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "核实：不是本公司客户（截图 u.png）")).andExpect(status().isOk()));
    assertThat(r.get("status").asString()).isEqualTo("WAITING_REVIEW");
    assertThat(diffStatus(d)).isEqualTo("WAITING_REVIEW");
    assertThat(orphans.unsettled()).as("等复核也挡确认").contains(d);
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ORPHAN_CLOSE' AND ref_id = ?", Long.class, String.valueOf(d));
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/approvals/" + aid + "/claim", f1).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SELF_INITIATED"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(diffStatus(d)).isEqualTo("WAITING_REVIEW");
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT handled_by FROM recon_diff WHERE id = ?", Long.class, d)).as("处理人 = 复核人").isEqualTo(f2.id());
    assertThat(orphans.unsettled()).doesNotContain(d);
  }

  @Test
  @DisplayName("B7-5 #161 复审：导入人（非管理员）不能标已处理、不能发起扣回 → 409 IMPORTER_SELF、不改状态、不记审计；按钮也不给")
  void importerCannotSettle() throws Exception {
    Who imp = who("fn", "财务导入");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("20.00"), String.valueOf(c), "WDR-I-1", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    importCsv(imp, "i.csv", TOPUP.exportWithdrawalsCsv());
    x.status = "failed";
    importCsv(imp, "i2.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", imp).andExpect(status().isOk());
    assertThat(rowActions(x.no, imp)).doesNotContain("close").doesNotContain("clawback");
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post(DIFFS + "/" + d + "/close", imp, Map.of("reason", "自己导入自己关")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    long adj0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c);
    post("/api/admin/funds/adjustments", imp, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT", "amount", new BigDecimal("20.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'ADJUSTMENT'", c)).isEqualTo(adj0);
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
  }

  /** 审批被拒前后核副作用（crm-batch-b#7）：这位员工名下的审计条数、审批单状态 / 领取人、调账单状态、差异状态 */
  List<Object> approvalSnap(Who by, long aid, long adj, long d) {
    List<Object> out = new java.util.ArrayList<>();
    out.add(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", by.id()));
    out.add(String.valueOf(jdbc.queryForMap("SELECT status, claimed_by FROM approval WHERE id = ?", aid)));
    out.add(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj));
    out.add(diffStatus(d));
    return out;
  }

  @Test
  @DisplayName("crm-batch-b#7（#355 审查 🟡2）：导入孤儿付款的人（非管理员）不能审它的扣回调账——领取、通过、驳回都 409 IMPORTER_SELF（什么都不改、不记审计），"
      + "列表置灰；另一位同事能审。管理员自己导入的能自己审，审计标管理员单人完成")
  void importerCannotApproveClawback() throws Exception {
    // 本用例造的行用例结束就删（恢复待确认，调账审批通过停在已通过·等执行、不动钱，都删得掉；本类的存量名单不调高）
    app.crm.arch.LeftoverRowsGuard.Marks marks = app.crm.arch.TestRows.mark();
    try {
      importerCannotApproveClawbackBody();
    } finally {
      app.crm.arch.TestRows.deleteDeletableSince(marks);
    }
  }

  void importerCannotApproveClawbackBody() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who imp = who("fn", "财务导入");
    Who sa = who("sa", "超管");
    long c = customer("0"); // 不充值：钱包没有只增的流水，客户行删得掉
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("25.00"), String.valueOf(c), "WDR-AP-1", "completed",
        point.plus(Duration.ofMinutes(3)));
    importCsv(imp, "ap.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long adj = body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT",
        "amount", new BigDecimal("25.00"), "source", "CLAWBACK", "reconDiffId", d, "reason", "扣回")).andExpect(status().isOk())).get("id").asLong();
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(adj));

    List<Object> s0 = approvalSnap(imp, aid, adj, d);
    post("/api/admin/approvals/" + aid + "/claim", imp).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(approvalSnap(imp, aid, adj, d)).as("领取被拒：什么都不改").isEqualTo(s0);
    jdbc.update("UPDATE approval SET status = 'CLAIMED', claimed_by = ?, claimed_by_name = ?, claimed_at = ? WHERE id = ?", imp.id(), "财务导入",
        java.sql.Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)), aid);
    List<Object> s1 = approvalSnap(imp, aid, adj, d);
    post("/api/admin/approvals/" + aid + "/approve", imp).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    post("/api/admin/approvals/" + aid + "/reject", imp, Map.of("reason", "自己导入自己驳")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(approvalSnap(imp, aid, adj, d)).as("通过、驳回被拒：什么都不改").isEqualTo(s1);
    jdbc.update("UPDATE approval SET status = 'PENDING', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL WHERE id = ?", aid);
    boolean seen = false;
    for (JsonNode it : getOk("/api/admin/approvals?tab=all", imp).path("rows")) {
      if (it.path("id").asLong() == aid) {
        seen = true;
        assertThat(it.path("canAct").asBoolean()).isFalse();
        assertThat(it.path("why").asString()).isEqualTo("IMPORTER_SELF");
      }
    }
    assertThat(seen).as("导入人在列表里看得到这张单").isTrue();
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isNotEqualTo("PENDING");

    // 管理员自己导入的另一笔：别人发起扣回，管理员自己领取、通过，审计标管理员单人完成
    FakeTopUp.Withdrawal y = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("6.00"), String.valueOf(c), "WDR-AP-2", "completed",
        point.plus(Duration.ofMinutes(4)));
    importCsv(sa, "ap2.csv", TOPUP.exportWithdrawalsCsv());
    long dy = diffId(y.no);
    post(DIFFS + "/" + dy + "/claim", f1).andExpect(status().isOk());
    long adjY = body(post("/api/admin/funds/adjustments", f1, Map.of("customerNo", no(c), "walletKind", "MAIN", "direction", "SUBTRACT",
        "amount", new BigDecimal("6.00"), "source", "CLAWBACK", "reconDiffId", dy, "reason", "扣回")).andExpect(status().isOk())).get("id").asLong();
    long aidY = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ADJUSTMENT' AND ref_id = ?", Long.class, String.valueOf(adjY));
    post("/api/admin/approvals/" + aidY + "/claim", sa).andExpect(status().isOk());
    post("/api/admin/approvals/" + aidY + "/approve", sa).andExpect(status().isOk());
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND action = '通过'"
        + " AND CAST(after_json AS CHAR) LIKE '%审批的这张调账是从本人导入 / 记下的差异发起的%'", String.valueOf(aidY))).isEqualTo(1);
  }

  @Test
  @DisplayName("B7-5 #161 复审 / Amos 12-23 管理员一个人就可以做所有事情：超管自己导入、自己标已处理（认得出的）、认不出客户的不经复核直接已处理，审计标管理员单人完成")
  void adminAloneCompletes() throws Exception {
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("20.00"), String.valueOf(c), "WDR-A-1", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    FakeTopUp.Withdrawal u = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000003", new BigDecimal("9.00"), "", "", "completed",
        point.plus(Duration.ofMinutes(3)));
    x.status = "reviewing";
    importCsv(sa, "a.csv", TOPUP.exportWithdrawalsCsv());
    x.status = "failed";
    importCsv(sa, "a2.csv", TOPUP.exportWithdrawalsCsv());
    long dx = diffId(x.no);
    long du = diffId(u.no);
    post(DIFFS + "/" + dx + "/claim", sa).andExpect(status().isOk());
    post(DIFFS + "/" + dx + "/close", sa, Map.of("reason", "TopUP 已失败（截图）")).andExpect(status().isOk());
    assertThat(diffStatus(dx)).isEqualTo("DONE");
    post(DIFFS + "/" + du + "/claim", sa).andExpect(status().isOk());
    JsonNode r = body(post(DIFFS + "/" + du + "/close", sa, Map.of("reason", "核实不是本公司客户")).andExpect(status().isOk()));
    assertThat(r.get("status").asString()).isEqualTo("DONE");
    assertThat(diffStatus(du)).isEqualTo("DONE");
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'ORPHAN_CLOSE' AND ref_id = ?", String.valueOf(du))).as("管理员不建复核单").isZero();
    for (long d : List.of(dx, du)) {
      String after = jdbc.queryForObject("SELECT CAST(after_json AS CHAR) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?"
          + " AND action = '核实后标已处理对账差异' ORDER BY id DESC LIMIT 1", String.class, String.valueOf(d));
      assertThat(after).contains("管理员单人完成");
    }
    assertThat(restricted(c)).isFalse();
  }

  @Test
  @DisplayName("B7-5 #161 复审 🟡1：认不出客户的孤儿付款复核也排除导入人——非管理员导入人领取 / 通过都 409 IMPORTER_SELF（不改审批单、不改差异、不记审计），列表置灰；另一位同事能审")
  void importerCannotReviewClose() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who imp = who("fn", "财务导入");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000004", new BigDecimal("11.00"), "", "", "completed",
        point.plus(Duration.ofMinutes(1)));
    importCsv(imp, "r.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "核实：不是本公司客户")).andExpect(status().isOk());
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ORPHAN_CLOSE' AND ref_id = ?", Long.class, String.valueOf(d));
    long au0 = count("SELECT COUNT(*) FROM audit_log");
    post("/api/admin/approvals/" + aid + "/claim", imp).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"))
        .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("导入这条孤儿付款的人不能复核它")));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("PENDING");
    // 通过：假设导入人已经领着（例如领取后才被记成导入人），通过时同一个判断再拦
    jdbc.update("UPDATE approval SET status = 'CLAIMED', claimed_by = ?, claimed_by_name = ?, claimed_at = ? WHERE id = ?", imp.id(), "财务导入",
        java.sql.Timestamp.valueOf(LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC)), aid);
    post("/api/admin/approvals/" + aid + "/approve", imp).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IMPORTER_SELF"));
    assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(au0);
    assertThat(jdbc.queryForObject("SELECT status FROM approval WHERE id = ?", String.class, aid)).isEqualTo("CLAIMED");
    assertThat(diffStatus(d)).isEqualTo("WAITING_REVIEW");
    jdbc.update("UPDATE approval SET status = 'PENDING', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL WHERE id = ?", aid);
    JsonNode list = getOk("/api/admin/approvals?tab=all", imp);
    boolean seen = false;
    for (JsonNode it : list.path("rows")) {
      if (it.path("id").asLong() == aid) {
        seen = true;
        assertThat(it.path("canAct").asBoolean()).isFalse();
        assertThat(it.path("why").asString()).isEqualTo("IMPORTER_SELF");
      }
    }
    assertThat(seen).as("导入人在列表里看得到这张单").isTrue();
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("B7-5 #161 复审 🟡1 / Amos 12-23：管理员（超管）自己导入的认不出客户孤儿付款，别人提交复核后管理员能自己领取、通过")
  void adminImporterCanReviewClose() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who sa = who("sa", "超管");
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", "TUnknownAddr0000000000000000000005", new BigDecimal("12.00"), "", "", "completed",
        point.plus(Duration.ofMinutes(1)));
    importCsv(sa, "ra.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "核实：不是本公司客户")).andExpect(status().isOk());
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE type = 'ORPHAN_CLOSE' AND ref_id = ?", Long.class, String.valueOf(d));
    post("/api/admin/approvals/" + aid + "/claim", sa).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", sa).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("B7-5 #161 复审 🟡3：管理员自己导入、自己标已处理时，别人刚把 TopUP 状态重新导入成已付 → 提示说准（DIFF_METHOD、最新状态 completed），不误报成导入人不能处理")
  void adminImporterRaceGetsAccurateText() throws Exception {
    Who sa = who("sa", "超管");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("26.00"), String.valueOf(c), "WDR-AR-1", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    importCsv(sa, "ar.csv", TOPUP.exportWithdrawalsCsv());
    x.status = "failed";
    importCsv(sa, "ar2.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", sa).andExpect(status().isOk());
    long au0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d));
    java.util.concurrent.atomic.AtomicReference<org.springframework.test.web.servlet.MvcResult> got = new java.util.concurrent.atomic.AtomicReference<>();
    Res r;
    try (java.sql.Connection gate = dataSource.getConnection()) {
      r = gateThenCommit(c, gate, "UPDATE recon_diff SET party_status = 'completed' WHERE id = ?", List.of(d), () -> {
        org.springframework.test.web.servlet.MvcResult m = post(DIFFS + "/" + d + "/close", sa, Map.of("reason", "TopUP 已失败")).andReturn();
        got.set(m);
        return m;
      });
    }
    assertThat(r.status()).isEqualTo(409);
    assertThat(r.code()).isEqualTo("DIFF_METHOD");
    assertThat(body(got.get()).path("message").asString()).contains("最新状态变成了「completed」").contains("只能发起扣回调账");
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d))).isEqualTo(au0);
  }

  @Test
  @DisplayName("B7-5 #161 复审：领取后、标已处理之前别人重新导入成已付（另一条连接改 party_status 后提交）→ 条件更新把关，409 DIFF_METHOD、状态不变、不记审计")
  void closeRacesReimportAsPaid() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who imp = who("fn", "财务导入");
    long c = customer("1000.00");
    usedAddress(c);
    restore();
    FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("25.00"), String.valueOf(c), "WDR-CR-1", "reviewing",
        point.plus(Duration.ofMinutes(2)));
    importCsv(imp, "cr.csv", TOPUP.exportWithdrawalsCsv());
    x.status = "failed";
    importCsv(imp, "cr2.csv", TOPUP.exportWithdrawalsCsv());
    long d = diffId(x.no);
    post(DIFFS + "/" + d + "/claim", f1).andExpect(status().isOk());
    long au0 = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d));
    Res r;
    try (java.sql.Connection gate = dataSource.getConnection()) {
      r = gateThenCommit(c, gate, "UPDATE recon_diff SET party_status = 'completed' WHERE id = ?", List.of(d),
          () -> post(DIFFS + "/" + d + "/close", f1, Map.of("reason", "TopUP 已失败")).andReturn());
    }
    assertThat(r.status()).isEqualTo(409);
    assertThat(r.code()).isEqualTo("DIFF_METHOD");
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ?", String.valueOf(d))).isEqualTo(au0);
    assertThat(restricted(c)).isTrue();
  }

  @Test
  @DisplayName("B7-5 #161 复审：收款地址比对——ERC20 / BSC 不分大小写（客户出过金到 0xAbC…，清单写小写 → 不提示），TRON 区分大小写（大小写不同 → 提示扣回前人工确认）")
  void addressCaseByChain() throws Exception {
    Who imp = who("fn", "财务导入");
    long c = customer("1000.00");
    usedAddress(c);
    String evm = "0xAbCdEf0123456789aBcDeF0123456789AbCdEf01";
    LocalDateTime t = utc(clock.instant().minus(Duration.ofDays(3)));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, server_day, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'DONE', ?, 10.00, 'MAIN', 'ERC20', ?, ?, ?, ?)", "WDR-EVM-" + System.nanoTime(), c, evm, t.toLocalDate(), t, t);
    restore();
    FakeTopUp.Withdrawal e = TOPUP.addOrphanWithdrawal("eth", evm.toLowerCase(java.util.Locale.ROOT), new BigDecimal("5.00"), String.valueOf(c), "WDR-EVM-1",
        "completed", point.plus(Duration.ofMinutes(2)));
    FakeTopUp.Withdrawal tr = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS.toLowerCase(java.util.Locale.ROOT), new BigDecimal("6.00"), String.valueOf(c),
        "WDR-TRX-1", "completed", point.plus(Duration.ofMinutes(3)));
    importCsv(imp, "case.csv", TOPUP.exportWithdrawalsCsv());
    assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE id = ?", String.class, diffId(e.no))).doesNotContain("扣回前人工确认");
    assertThat(jdbc.queryForObject("SELECT detail FROM recon_diff WHERE id = ?", String.class, diffId(tr.no))).contains("扣回前人工确认");
  }

  @Autowired app.crm.restore.api.RestoreConfirmOps confirmOps;

  @Test
  @DisplayName("B7-5 接线 B7-4：有没了结的孤儿差异 → crm restore-confirm 预览被挡（列差异号）；扣回审批通过（已通过·等执行）后 → 预览第一组是孤儿调账、带孤儿汇总，确认后第一轮先执行它、系统撤限制")
  void restoreConfirmRunsOrphanAdjustmentFirst() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    Who imp = who("fn", "财务导入");
    Map<Long, String[]> parked = new java.util.HashMap<>();
    jdbc.query("SELECT id, status, restore_check FROM fund_tx WHERE status IN ('PENDING_FIN_CONFIRM','APPROVED_WAITING') OR restore_check='PENDING_CHECK'",
        rs -> {
          parked.put(rs.getLong(1), new String[] {rs.getString(2), rs.getString(3)});
        });
    for (Long id : parked.keySet()) jdbc.update("UPDATE fund_tx SET status='PARKED', restore_check='PARKED' WHERE id=?", id);
    try {
      long c = customer("1000.00");
      usedAddress(c);
      restore();
      FakeTopUp.Withdrawal x = TOPUP.addOrphanWithdrawal("tron", TRON_ADDRESS, new BigDecimal("300.00"), String.valueOf(c), "WDR-RC-1", "completed",
          point.plus(Duration.ofMinutes(20)));
      importCsv(imp, "rc.csv", TOPUP.exportWithdrawalsCsv());
      long d = diffId(x.no);
      Map<String, String> id = Map.of("path", "ssh-key", "loginUser", "amos");
      try {
        confirmOps.preview("Amos", "Amos", id);
        org.junit.jupiter.api.Assertions.fail("应当被挡");
      } catch (app.crm.common.error.BizException e) {
        assertThat(e.code()).isEqualTo("RESTORE_BLOCKED");
        assertThat(e.getMessage()).contains("孤儿差异 #" + d);
      }
      assertThat(jdbc.queryForObject("SELECT pending FROM restore_state WHERE id = 1", Boolean.class)).isTrue();
      long adj = clawback(c, d, "300.00", f1, f2);
      assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("APPROVED_WAITING");
      String adjNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, adj);
      // 已通过·等执行的单要先在恢复核对页"标已核对"（B7-3 / B7-4 的口径，孤儿调账不例外）
      post("/api/admin/funds/restore-check/items/" + adj + "/checked", f1, Map.of("note", "孤儿付款扣回，已核")).andExpect(status().isOk());
      Map<String, Object> view = confirmOps.preview("Amos", "Amos", id);
      @SuppressWarnings("unchecked") List<Map<String, Object>> groups = (List<Map<String, Object>>) view.get("groups");
      assertThat(groups.get(0).get("group")).isEqualTo("ORPHAN_ADJUST");
      assertThat((List<Object>) groups.get(0).get("nos")).containsExactly((Object) adjNo);
      @SuppressWarnings("unchecked") Map<String, Object> sum = (Map<String, Object>) view.get("orphans");
      assertThat(((Number) sum.get("waitingAdjustment")).intValue()).isEqualTo(1);
      assertThat(((Number) sum.get("unsettled")).intValue()).isZero();
      for (int g = 1; g < groups.size(); g++) assertThat((List<Object>) groups.get(g).get("nos")).as("别的组").doesNotContain((Object) adjNo);
      int total = ((Number) view.get("totalCount")).intValue();
      confirmOps.confirm("Amos", "Amos", id, (String) view.get("digest"), total);
      confirmOps.resumeRound();
      assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE id = ?", String.class, adj)).isEqualTo("DONE");
      assertThat(diffStatus(d)).isEqualTo("DONE");
      assertThat(wallet.read(c, Wallets.MAIN).balance()).isEqualByComparingTo("700.00");
      assertThat(restricted(c)).as("执行后系统撤限制").isFalse();
    } finally {
      for (var e : parked.entrySet()) jdbc.update("UPDATE fund_tx SET status=?, restore_check=? WHERE id=?", e.getValue()[0], e.getValue()[1], e.getKey());
    }
  }

}
