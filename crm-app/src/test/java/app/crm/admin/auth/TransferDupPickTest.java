package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.docno.DocNo;
import app.crm.common.error.BizException;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.mtsync.api.MtGatewayClient;
import tools.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 资金第 4 条（Amos 01-01 定；crm-batch-b#1）：入金（钱包 → MT5 划转）在 MT5 同单号有多笔时，财务选其中一笔记完成、另一位复核通过才生效；
 * 其余几笔转对账差异（MT5_DUP_DEAL），不自动退款。主流程：财务 F1 选一笔 → 审批单 → 财务 F2 通过 → 单子完成、冻结结算、其余转差异；
 * 另有驳回后可以重选、两个待复核不能并存、待复核时不能标完成、别人先标完成后通过回 409 不重复完成、管理员单人完成。
 * MT5 用假网关（{@link Deals}，按备注给回包），只在本类的上下文里替换。
 */
@org.junit.jupiter.api.extension.ExtendWith(app.crm.arch.TestRows.CleanupAfterClass.class)
class TransferDupPickTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/funds/transfers/";
  static final AtomicLong SEQ = new AtomicLong(700_000 + System.nanoTime() % 90_000);

  /** 假 MT5：按备注给余额类成交，没登记的按查询失败 */
  static final class Deals extends MtGatewayClient {
    final Map<String, List<Map<String, Object>>> byRemark = new ConcurrentHashMap<>();
    volatile java.util.function.Consumer<String> onQuery;

    Deals() {
      super("", "", Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    @Override
    public List<Map<String, Object>> findBalanceDeals(long login, String remark, Instant fromUtc, Instant toUtc) {
      java.util.function.Consumer<String> h = onQuery;
      if (h != null) h.accept(remark);
      List<Map<String, Object>> l = byRemark.get(remark);
      if (l == null) throw new BizException(502, "GATEWAY_DEAL_QUERY", "用例：没登记的单按查询失败");
      return l;
    }
  }

  @TestConfiguration
  static class Cfg {
    @Bean
    @Primary
    Deals dupPickDeals() {
      return new Deals();
    }
  }

  @Autowired Deals mt5;
  @Autowired Customers customers;
  @Autowired WalletOps wallets;
  @Autowired app.crm.funds.api.Wallets walletRows;
  @Autowired PlatformTransactionManager txm;
  @Autowired java.time.Clock clock;
  @Autowired app.crm.funds.transfer.TransferService transfers;

  record Order(long id, long customer, String no) {}

  /**
   * 本类共用一位客户、三位员工（类结束由 {@link app.crm.arch.TestRows.CleanupAfterClass} 删能删的；复核通过结算会写只增的钱包流水，
   * 这位客户和那几张已完成的单删不掉，员工有只增的审批步骤也删不掉——共用是为了留下的行最少）
   */
  static Long shared;
  static Who f1;
  static Who f2;
  static Who sa;

  long customer() throws Exception {
    if (shared == null) {
      String email = "dup-pick-" + System.nanoTime() + "@example.test";
      long c = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "选笔客户", null, null, "自然流量", null,
          "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
      walletRows.createBoth(c);
      shared = c;
      f1 = who("fn", "选笔财务F1");
      f2 = who("fn", "选笔财务F2");
      sa = who("sa", "选笔超管");
    }
    return shared;
  }

  /**
   * 一张 30.00 的钱包 → MT5 划转：主钱包直接加 30 余额、30 冻结（不经 WalletOps，不留只增的钱包流水，没通过的单类结束能删掉），
   * 单子因 MT5 同单号多笔转了待人工；MT5 上两笔 30.00（D1、D2）和一笔 5.00（D3）
   */
  Order dupOrder() throws Exception {
    long c = customer();
    String no = DocNo.format(DocNo.Type.W2M, ServerTime.serverDay(clock.instant()), SEQ.incrementAndGet());
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, sent_at_utc, reason, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'MANUAL', ?, ?, 30.00, UTC_TIMESTAMP(3), 'MT5 同单号多笔（3 笔：D1 30.00、D2 30.00、D3 5.00）', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        no, c, 8_800_000L + c % 100_000);
    long id = count("SELECT id FROM fund_tx WHERE tx_no = ?", no);
    jdbc.update("UPDATE wallet SET balance = balance + 30, frozen = frozen + 30 WHERE customer_id = ? AND kind = 'MAIN'", c);
    List<Map<String, Object>> deals = new ArrayList<>();
    deals.add(Map.of("ticket", "D1-" + id, "action", 2, "profit", "30.00"));
    deals.add(Map.of("ticket", "D2-" + id, "action", 2, "profit", "30.00"));
    deals.add(Map.of("ticket", "D3-" + id, "action", 2, "profit", "5.00"));
    mt5.byRemark.put(DocNo.mt5Comment(no), deals);
    return new Order(id, c, no);
  }

  /** 主钱包 余额 / 冻结 */
  BigDecimal[] wallet(long c) {
    return jdbc.queryForObject("SELECT balance, frozen FROM wallet WHERE customer_id = ? AND kind = 'MAIN'",
        (rs, i) -> new BigDecimal[] {rs.getBigDecimal(1), rs.getBigDecimal(2)}, c);
  }

  /** 和 before 比：余额、冻结各变了多少（"-30.00/-30.00" 这样） */
  String moved(BigDecimal[] before, long c) {
    BigDecimal[] now = wallet(c);
    return now[0].subtract(before[0]).setScale(2).toPlainString() + "/" + now[1].subtract(before[1]).setScale(2).toPlainString();
  }

  Map<String, Object> pick(String ticket) {
    return Map.of("ticket", ticket, "reason", "核对 MT5 后台，第一笔是正常执行的", "confirm", true);
  }

  String one(String sql, Object... args) {
    return jdbc.queryForObject(sql, String.class, args);
  }

  String fundStatus(long fundId) {
    return one("SELECT status FROM fund_tx WHERE id = ?", fundId);
  }

  long approvalOf(String no) {
    return count("SELECT id FROM approval WHERE approval_no = ?", no);
  }

  /** 某个对象（资金单 / 审批单 / 差异）的审计条数：被拒前后比，核对被拒没写审计 */
  long audits(String objectType, long objectId) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = ? AND object_id = ?", objectType, String.valueOf(objectId));
  }

  /** 这张资金单在钱包流水里记了几行（按资金单找，不受同一客户名下别的单影响；审查 crm-review#74 🟢3） */
  long ledgerRows(long fundId) {
    return count("SELECT COUNT(*) FROM wallet_ledger WHERE fund_tx_id = ?", fundId);
  }

  long diffs(long fundId) {
    return count("SELECT COUNT(*) FROM recon_diff WHERE diff_type = 'MT5_DUP_DEAL' AND fund_tx_id = ?", fundId);
  }

  @Test
  @DisplayName("主流程：财务选一笔 → 另一位财务复核通过 → 按选的那笔记完成、冻结结算，其余两笔转对账差异（不退款），审计、站内信都有")
  void mainFlow() throws Exception {
    Order o = dupOrder();
    BigDecimal[] before = wallet(o.customer());
    String notices = "SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND title_zh = '划转完成'";
    long noticesBefore = count(notices, o.customer());
    JsonNode list = getOk(BASE + o.id() + "/same-no-deals", f1);
    assertThat(list.get("duplicate").asBoolean()).isTrue();
    assertThat(list.get("deals")).hasSize(3);
    assertThat(list.get("deals").get(0).get("matches").asBoolean()).isTrue();
    assertThat(list.get("deals").get(2).get("matches").asBoolean()).isFalse();

    String aprNo = body(post(BASE + o.id() + "/pick-deal", f1, pick("D1-" + o.id())).andExpect(status().isOk())).get("approvalNo").asString();
    // 只提交了复核：单子还是待人工、钱没动、没有差异
    assertThat(fundStatus(o.id())).isEqualTo("MANUAL");
    assertThat(moved(before, o.customer())).isEqualTo("0.00/0.00");
    assertThat(diffs(o.id())).isZero();
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '提交同单号多笔选一笔记完成'", String.valueOf(o.id())))
        .isEqualTo(1);
    long aid = approvalOf(aprNo);
    // 发起人自己不能审：被拒后审批单没人领、不多审计
    long aprAuditsBefore = audits("approval", aid);
    post("/api/admin/approvals/" + aid + "/claim", f1).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SELF_INITIATED"));
    assertThat(audits("approval", aid)).isEqualTo(aprAuditsBefore);
    assertThat(count("SELECT COUNT(*) FROM approval WHERE id = ? AND claimed_by IS NULL", aid)).isEqualTo(1);
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());

    assertThat(fundStatus(o.id())).isEqualTo("DONE");
    assertThat(one("SELECT mt5_deal FROM fund_tx WHERE id = ?", o.id())).isEqualTo("D1-" + o.id());
    assertThat(moved(before, o.customer())).isEqualTo("-30.00/-30.00");
    assertThat(diffs(o.id())).isEqualTo(2);
    assertThat(jdbc.queryForList("SELECT ref_no FROM recon_diff WHERE diff_type = 'MT5_DUP_DEAL' AND fund_tx_id = ?", String.class, o.id()))
        .containsExactlyInAnyOrder("D2-" + o.id(), "D3-" + o.id());
    assertThat(one("SELECT CONCAT(party, '/', party_amount, '/', status) FROM recon_diff WHERE diff_type = 'MT5_DUP_DEAL' AND ref_no = ?", "D2-" + o.id()))
        .isEqualTo("MT5/30.00/OPEN");
    assertThat(one("SELECT status FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isEqualTo("APPROVED");
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'fund_tx' AND object_id = ? AND action = '同单号多笔选一笔记完成'", String.valueOf(o.id())))
        .isEqualTo(1);
    assertThat(count(notices, o.customer())).isEqualTo(noticesBefore + 1);

    // #342 审查 crm-review#69 🔴3：其余几笔的差异涉及钱，不能"核实后标已处理"（关闭入口等扣回一起做）；领取了也不行
    long diff = count("SELECT id FROM recon_diff WHERE diff_type = 'MT5_DUP_DEAL' AND ref_no = ?", "D2-" + o.id());
    post("/api/admin/recon/diffs/" + diff + "/claim", sa).andExpect(status().isOk());
    long diffAuditsBefore = audits("recon_diff", diff);
    post("/api/admin/recon/diffs/" + diff + "/close", sa, Map.of("reason", "MT5 后台已冲回")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(one("SELECT status FROM recon_diff WHERE id = ?", diff)).isEqualTo("PROCESSING");
    assertThat(audits("recon_diff", diff)).isEqualTo(diffAuditsBefore);
  }

  @Test
  @DisplayName("只能选金额对得上、MT5 上查得到的那笔；不是多笔的待人工单不能选；没二次确认 400")
  void pickGuards() throws Exception {
    Order o = dupOrder();
    BigDecimal[] before = wallet(o.customer());
    long auditsBefore = audits("fund_tx", o.id());
    post(BASE + o.id() + "/pick-deal", f1, pick("D3-" + o.id())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TICKET_AMOUNT"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    post(BASE + o.id() + "/pick-deal", f1, pick("NOPE")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TICKET_NOT_FOUND"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    post(BASE + o.id() + "/pick-deal", f1, Map.of("ticket", "D1-" + o.id(), "reason", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("CONFIRM_REQUIRED"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    jdbc.update("UPDATE fund_tx SET reason = '状态不明满 30 分钟' WHERE id = ?", o.id());
    post(BASE + o.id() + "/pick-deal", f1, pick("D1-" + o.id())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("NOT_DUP"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    assertThat(count("SELECT COUNT(*) FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isZero();
    assertThat(moved(before, o.customer())).isEqualTo("0.00/0.00");
    assertThat(fundStatus(o.id())).isEqualTo("MANUAL");
  }

  @Test
  @DisplayName("一张单同时只有一个待复核的选择；待复核时不能标完成 / 标失败；驳回后照旧待人工、可以重选")
  void onePendingAndReject() throws Exception {
    Order o = dupOrder();
    BigDecimal[] before = wallet(o.customer());
    String aprNo = body(post(BASE + o.id() + "/pick-deal", f1, pick("D1-" + o.id())).andExpect(status().isOk())).get("approvalNo").asString();
    long auditsBefore = audits("fund_tx", o.id());
    post(BASE + o.id() + "/pick-deal", f2, pick("D2-" + o.id())).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PICK_PENDING"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    post(BASE + o.id() + "/mark-done", f2, Map.of("reason", "MT5 有", "confirm", true)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PICK_PENDING"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    assertThat(fundStatus(o.id())).isEqualTo("MANUAL");
    post(BASE + o.id() + "/mark-failed", f2, Map.of("reason", "MT5 没有", "confirm", true)).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PICK_PENDING"));
    assertThat(audits("fund_tx", o.id())).isEqualTo(auditsBefore);
    assertThat(fundStatus(o.id())).isEqualTo("MANUAL");
    assertThat(moved(before, o.customer())).isEqualTo("0.00/0.00");
    long aid = approvalOf(aprNo);
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/reject", f2, Map.of("reason", "选错了")).andExpect(status().isOk());
    assertThat(fundStatus(o.id())).isEqualTo("MANUAL");
    assertThat(moved(before, o.customer())).isEqualTo("0.00/0.00");
    assertThat(diffs(o.id())).isZero();
    assertThat(one("SELECT status FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isEqualTo("REJECTED");
    post(BASE + o.id() + "/pick-deal", f2, pick("D2-" + o.id())).andExpect(status().isOk());
  }

  @Test
  @DisplayName("并发：两人同时提交同一张单，只有一个建成待复核；待复核期间别人已经标完成（绕过界面直接改库模拟），通过回 409、钱不再结算一次")
  void noDoubleCompletion() throws Exception {
    Order o = dupOrder();
    BigDecimal[] before = wallet(o.customer());
    List<Res> r = race("SELECT 1 FROM fund_tx WHERE id = ? FOR UPDATE", o.id(),
        () -> post(BASE + o.id() + "/pick-deal", f1, pick("D1-" + o.id())).andReturn(),
        () -> post(BASE + o.id() + "/pick-deal", f2, pick("D2-" + o.id())).andReturn());
    assertThat(r).extracting(Res::status).containsExactlyInAnyOrder(200, 409);
    assertThat(r).extracting(Res::code).contains("PICK_PENDING");
    assertThat(count("SELECT COUNT(*) FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM approval WHERE type = 'DUP_DEAL_PICK' AND ref_id IN (SELECT CAST(id AS CHAR) FROM transfer_dup_pick WHERE fund_tx_id = ?)",
        o.id())).isEqualTo(1);
    String aprNo = one("SELECT approval_no FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id());
    long initiator = count("SELECT picked_by FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id());
    Who reviewer = initiator == f1.id() ? f2 : f1;
    // 模拟"别的路径已经把这张单记完成"（状态改完成、钱已结算）
    new TransactionTemplate(txm).executeWithoutResult(s -> wallets.settleFrozen(o.customer(), "MAIN", new BigDecimal("30.00"), o.id()));
    jdbc.update("UPDATE fund_tx SET status = 'DONE' WHERE id = ?", o.id());
    long aid = approvalOf(aprNo);
    post("/api/admin/approvals/" + aid + "/claim", reviewer).andExpect(status().isOk());
    long fundAudits = audits("fund_tx", o.id());
    post("/api/admin/approvals/" + aid + "/approve", reviewer).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HANDLER_REJECTED"))
        .andExpect(jsonPath("$.why").value("NOT_DUP"));
    assertThat(moved(before, o.customer())).isEqualTo("-30.00/-30.00");
    assertThat(diffs(o.id())).isZero();
    assertThat(one("SELECT status FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isEqualTo("PENDING");
    assertThat(audits("fund_tx", o.id())).as("被拒没写\"同单号多笔选一笔记完成\"审计").isEqualTo(fundAudits);
  }

  @Test
  @DisplayName("审查 review#74：普通读没看到待复核、查 MT5 期间有人提交了选择 → done 锁住资金单后再判一次挡住")
  void reviewRaceAfterPlainRead() throws Exception {
    Order o = dupOrder();
    long oid = o.id();
    String remark = DocNo.mt5Comment(o.no());
    mt5.byRemark.put(remark, List.of(Map.of("ticket", "S1-" + oid, "action", 2, "profit", "30.00")));
    mt5.onQuery = rm -> {
      if (!rm.equals(remark)) return;
      mt5.onQuery = null;
      jdbc.update("INSERT INTO transfer_dup_pick (fund_tx_id, ticket, others_json, reason, approval_no, status, pending_key, picked_by, picked_by_name, created_at)"
          + " VALUES (?, ?, '[]', 'race', ?, 'PENDING', ?, 1, 'race', UTC_TIMESTAMP(3))", oid, "D1-" + oid, "RACE" + oid, oid);
    };
    try {
      transfers.resolveUnknown();
      assertThat(count("SELECT COUNT(*) FROM transfer_dup_pick WHERE pending_key = ?", oid)).as("钩子确实插进了待复核").isEqualTo(1);
      assertThat(fundStatus(oid)).isEqualTo("MANUAL");
      assertThat(ledgerRows(oid)).as("钱包没有按这张单结算").isZero();
    } finally {
      mt5.onQuery = null;
      jdbc.update("DELETE FROM transfer_dup_pick WHERE approval_no = ?", "RACE" + oid);
      mt5.byRemark.remove(remark);
    }
  }

  @Test
  @DisplayName("#342 审查 crm-review#69 🟡1：待复核期间定时\"不明再查\"跳过这张单——MT5 后来只剩一笔对得上的，也不自动记完成；没有待复核的同类单照常记完成")
  void resolveSkipsPendingPick() throws Exception {
    Order o = dupOrder();
    body(post(BASE + o.id() + "/pick-deal", f1, pick("D1-" + o.id())).andExpect(status().isOk()));
    Order ctl = dupOrder(); // 对照：id 比 o 大，它被这一轮查到说明 o 也在这一批里（按 id 取前 200 张）
    for (Order x : List.of(o, ctl)) mt5.byRemark.put(DocNo.mt5Comment(x.no()), List.of(Map.of("ticket", "S1-" + x.id(), "action", 2, "profit", "30.00")));
    try {
      transfers.resolveUnknown();
      assertThat(fundStatus(ctl.id())).as("对照单照常记完成").isEqualTo("DONE");
      assertThat(ledgerRows(ctl.id())).as("对照单结算了").isPositive();
      assertThat(fundStatus(o.id())).as("有待复核的选择：不自动记完成").isEqualTo("MANUAL");
      assertThat(one("SELECT status FROM transfer_dup_pick WHERE fund_tx_id = ?", o.id())).isEqualTo("PENDING");
      assertThat(ledgerRows(o.id())).as("钱包没有按这张单结算").isZero();
    } finally {
      mt5.byRemark.remove(DocNo.mt5Comment(o.no()));
      mt5.byRemark.remove(DocNo.mt5Comment(ctl.no()));
    }
  }

  @Test
  @DisplayName("管理员（超管）一人完成：自己提交、自己通过（Amos 12-23），审计标管理员单人完成")
  void superAdminAlone() throws Exception {
    Order o = dupOrder();
    BigDecimal[] before = wallet(o.customer());
    String aprNo = body(post(BASE + o.id() + "/pick-deal", sa, pick("D2-" + o.id())).andExpect(status().isOk())).get("approvalNo").asString();
    long aid = approvalOf(aprNo);
    post("/api/admin/approvals/" + aid + "/claim", sa).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", sa).andExpect(status().isOk());
    assertThat(fundStatus(o.id())).isEqualTo("DONE");
    assertThat(one("SELECT mt5_deal FROM fund_tx WHERE id = ?", o.id())).isEqualTo("D2-" + o.id());
    assertThat(diffs(o.id())).isEqualTo(2);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'approval' AND object_id = ? AND after_json LIKE '%adminAlone%'", String.valueOf(aid)))
        .isGreaterThanOrEqualTo(1);
  }
}
