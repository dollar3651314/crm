package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.Customers;
import app.crm.funds.api.WalletOps;
import app.crm.funds.api.Wallets;
import app.crm.recon.api.ReconDiffs;
import app.crm.recon.internal.ReconDiffService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * 第 6 批 B6-3 对账差异处理页（说明书 R-13-05、06、10，13.3；任务书 -3 B6-3）：领取 → 认领 / 核实后标已处理 / 发起扣回调账 → 审批 → 自动已处理；
 * 30 分钟释放、24 小时标红、等调账超 3 天每天提醒；两人同时领取只一个成功（闸门 + data_lock_waits）；权限、数据范围的反例数审计条数。
 * 差异本身由 B6-2 的日对账记（这里经 {@link ReconDiffs#record} 记一条同样形状的，模拟 B6-2 的产出）。
 */
class ReconDiffPageTest extends ApprovalTestSupport {
  static final String BASE = "/api/admin/recon/diffs";
  static final String GATE_DIFF = "SELECT id FROM recon_diff WHERE id = ? FOR UPDATE";

  @Autowired ReconDiffs diffs;
  @Autowired ReconDiffService service;
  @Autowired Customers customers;
  @Autowired Wallets wallets;
  @Autowired WalletOps wallet;
  @Autowired PlatformTransactionManager txm;

  @AfterEach
  void tearDown() {
    pool.shutdownNow();
  }

  // ---------------------------------------------------------------- 造数据

  long customer(String main, String commission, Long salesId) {
    String email = "b63-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "CN", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    if (salesId != null) jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", salesId, id);
    wallets.createBoth(id);
    TransactionTemplate tx = new TransactionTemplate(txm);
    if (new BigDecimal(main).signum() > 0) tx.executeWithoutResult(s -> wallet.credit(id, Wallets.MAIN, new BigDecimal(main), null));
    if (new BigDecimal(commission).signum() > 0) tx.executeWithoutResult(s -> wallet.credit(id, Wallets.COMMISSION, new BigDecimal(commission), null));
    return id;
  }

  String customerNo(long id) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
  }

  /** 记一条 MT5 差异（同 B6-2 的形状），返回 id */
  long diff(String type, String ref, Long customerId, String crmAmount, String partyAmount) {
    diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, type, ref, customerId, null,
        crmAmount == null ? null : new BigDecimal(crmAmount), partyAmount == null ? null : new BigDecimal(partyAmount), partyAmount, "测试差异"));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE party = 'MT5' AND diff_type = ? AND ref_no = ?", Long.class, type, ref);
  }

  /** 让这个客户成为顶级 IB，返回 ib_node.id */
  long ibNode(long customerId) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, 'ACTIVE', NOW(3), NOW(3))",
        customerId);
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
  }

  /** 按 IB 拆的成交差异（B6-2 的形状：关联号 deal:IB、客户 = 这个 IB、ib_id = 这个 IB、CRM 金额 = 它在这笔的佣金），返回 id */
  long ibDiff(String type, String deal, long ibCustomer, String crmAmount, Long crmVol, Long partyVol) {
    long ib = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, ibCustomer).stream().findFirst().orElseGet(() -> ibNode(ibCustomer));
    String ref = deal + ":" + ib;
    diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, type, ref, ibCustomer, null, new BigDecimal(crmAmount), null, null,
        "测试差异", 5100001L, crmVol, partyVol, ib));
    return jdbc.queryForObject("SELECT id FROM recon_diff WHERE party = 'MT5' AND diff_type = ? AND ref_no = ?", Long.class, type, ref);
  }

  static String ref(String p) {
    return p + "-" + System.nanoTime() % 1_000_000_000L;
  }

  String diffStatus(long id) {
    return jdbc.queryForObject("SELECT status FROM recon_diff WHERE id = ?", String.class, id);
  }

  long audits(long id, String action) {
    return count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ? AND action = ?", String.valueOf(id), action);
  }

  /** 审计总条数：被拒的写操作前后读一次，核对一条都没记 */
  long allAudits() {
    return count("SELECT COUNT(*) FROM audit_log");
  }

  long overreach(Who w) {
    return count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", w.id());
  }

  BigDecimal balance(long customerId, String kind) {
    return wallet.read(customerId, kind).balance();
  }

  /** 列表里按关联号找一行（q 精确到这条，统计卡也只数它） */
  JsonNode list(Who by, String q) throws Exception {
    return getOk(BASE + "?q=" + q, by);
  }

  /** 超管新建一个角色（给定权限点、数据范围），放一位员工进去，返回已登录的 */
  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "对账" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(status().isOk())).get("id").asLong();
    Staff t = staff("cs", "对账员");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  // ---------------------------------------------------------------- 主路径

  @Test
  @DisplayName("AC-13-01（B6-3 这一半，W⑬-1）：MT5 另有 1 笔备注不是 CRM# 的 +50.00 余额成交 → 财务领取、认领（原因 + 经办人）→ 差异已处理，多一张\"MT5 后台改余额\"资金单 50.00，钱包不变；"
      + "重跑对账再记同一条不多出差异、不重新打开；领取、认领各一条高危审计")
  void AC_13_01_认领MT5后台改余额() throws Exception {
    Who f1 = who("fn", "财务F1");
    long c = customer("100.00", "0", null);
    String deal = ref("90001");
    long d = diff(ReconDiffs.MT5_NON_CRM_BALANCE, deal, c, null, "50.00");

    JsonNode row = list(f1, deal).get("items").get(0);
    assertThat(row.get("status").asString()).isEqualTo("OPEN");
    assertThat(row.get("partyAmount").decimalValue()).isEqualByComparingTo("50.00");
    assertThat(row.get("actions").toString()).contains("claim");

    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PROCESSING"));
    row = list(f1, deal).get("items").get(0);
    assertThat(row.get("claimedByMe").asBoolean()).isTrue();
    assertThat(row.get("actions").toString()).contains("acknowledge", "release").doesNotContain("clawback", "close");

    long a0 = allAudits();
    post(BASE + "/" + d + "/acknowledge", f1, Map.of("reason", "")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("REASON_REQUIRED"));
    assertThat(allAudits()).as("原因空被拒：不记审计").isEqualTo(a0);
    assertThat(diffStatus(d)).as("原因空被拒：还是处理中").isEqualTo("PROCESSING");
    String no = body(post(BASE + "/" + d + "/acknowledge", f1, Map.of("reason", "运营在 MT5 后台手工补了 50")).andExpect(status().isOk())).get("fundTxNo").asString();

    assertThat(diffStatus(d)).isEqualTo("DONE");
    Map<String, Object> h = jdbc.queryForMap("SELECT handle_method, handle_reason, handled_by, handle_fund_tx_id FROM recon_diff WHERE id = ?", d);
    assertThat(h.get("handle_method")).isEqualTo("ACKNOWLEDGE");
    assertThat(h.get("handle_reason")).isEqualTo("运营在 MT5 后台手工补了 50");
    assertThat(((Number) h.get("handled_by")).longValue()).isEqualTo(f1.id());
    Map<String, Object> f = jdbc.queryForMap("SELECT id, type, status, amount, mt5_deal, customer_id, source FROM fund_tx WHERE tx_no = ?", no);
    assertThat(f.get("type")).isEqualTo("MT5_BALANCE");
    assertThat(f.get("status")).isEqualTo("DONE");
    assertThat((BigDecimal) f.get("amount")).isEqualByComparingTo("50.00");
    assertThat(f.get("mt5_deal")).isEqualTo(deal);
    assertThat(f.get("source")).isEqualTo("ADD");
    assertThat(((Number) f.get("customer_id")).longValue()).isEqualTo(c);
    assertThat(((Number) h.get("handle_fund_tx_id")).longValue()).isEqualTo(((Number) f.get("id")).longValue());
    assertThat(balance(c, Wallets.MAIN)).as("只记录，钱包不变").isEqualByComparingTo("100.00");
    assertThat(count("SELECT COUNT(*) FROM wallet_ledger l JOIN wallet w ON w.id = l.wallet_id WHERE w.customer_id = ?", c)).as("没有新的钱包流水（建客户时入的 1 笔）").isEqualTo(1);
    assertThat(audits(d, "领取对账差异")).isEqualTo(1);
    assertThat(audits(d, "认领对账差异")).isEqualTo(1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'recon_diff' AND object_id = ? AND high_risk = 1", String.valueOf(d))).isEqualTo(2);

    // 重跑对账：同一条再记一次 → 不多一行、不重新打开
    assertThat(diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, ReconDiffs.MT5_NON_CRM_BALANCE, deal, c, null, null,
        new BigDecimal("50.00"), "50.00", "测试差异"))).isFalse();
    assertThat(count("SELECT COUNT(*) FROM recon_diff WHERE ref_no = ?", deal)).isEqualTo(1);
    assertThat(diffStatus(d)).isEqualTo("DONE");
    // 已处理的不能再领取、放回
    long a1 = allAudits();
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_OPEN"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(d)).isEqualTo("DONE");
    post(BASE + "/" + d + "/release", f1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(d)).isEqualTo("DONE");
  }

  @Test
  @DisplayName("AC-38-17（B6-3 这一半）：成交被删的差异按 IB 拆（Q3），IB C 那条 6.00 → F1 领取、发起扣回调账（佣金钱包）→ 差异\"处理中·等调账审批\"→ F2 审批通过 → "
      + "C 的佣金钱包扣回 6.00、资金单类型为调账、差异自动已处理（处理人 F1）；扣主钱包 400、没领取的 409")
  void AC_38_17_扣回调账通过自动已处理() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long ib = customer("20.00", "10.00", null);
    String deal = ref("80001");
    long d = ibDiff(ReconDiffs.DEAL_MISSING, deal, ib, "6.00", 10_000L, null);
    Map<String, Object> claw = new HashMap<>(Map.of("customerNo", customerNo(ib), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("6.00"), "source", "CLAWBACK", "reconDiffId", d, "reason", "成交在 MT5 被删，扣回 C 的佣金"));

    long a0 = allAudits();
    long tx0 = count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", ib);
    post("/api/admin/funds/adjustments", f1, claw).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(diffStatus(d)).as("没领取不能发起").isEqualTo("OPEN");
    assertThat(allAudits()).isEqualTo(a0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", ib)).as("没有调账单").isEqualTo(tx0);
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    Map<String, Object> wrongWallet = new HashMap<>(claw);
    wrongWallet.put("walletKind", "MAIN");
    long a1 = allAudits();
    post("/api/admin/funds/adjustments", f1, wrongWallet).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_WALLET"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", ib)).as("扣主钱包被拒：没有调账单").isEqualTo(tx0);
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    post(BASE + "/" + d + "/close", f1, Map.of("reason", "不扣了")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_METHOD"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(d)).as("有佣金金额的不能直接标已处理").isEqualTo("PROCESSING");
    // 成交被删：金额必须正好是这个 IB 在这笔的佣金；扣回对象是 ib_id 对应的 IB，换成别的客户（例如这笔的交易员）400
    Map<String, Object> partial = new HashMap<>(claw);
    partial.put("amount", new BigDecimal("5.00"));
    post("/api/admin/funds/adjustments", f1, partial).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    assertThat(allAudits()).isEqualTo(a1);
    // crm-accept-fix#1（整体验收 🟡1：调账收了 JSON 数字 1e1）：金额写法不对——数字 1e1 / 6e0、字符串 "6e0"、全角"６"——400 AMOUNT_INVALID reason=FORMAT，
    // 不建调账单、不记审计、差异仍在处理中（严格解析在请求体解析时就拒，走不到业务规则）
    Map<String, Object> fmt = new HashMap<>(claw);
    fmt.put("amount", "__AMT__");
    for (String v : List.of("1e1", "6e0", "6E0", "\"6e0\"", "\"\uFF16\"", "\"+6\"")) {
      var r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/admin/funds/adjustments").with(x -> {
        x.setRemoteAddr(OFFICE_IP);
        return x;
      }).cookie(f1.c()).contentType("application/json").content(JSON.writeValueAsString(fmt).replace("\"__AMT__\"", v)))
          .andExpect(status().isBadRequest()).andReturn();
      assertThat(body(r).get("code").asString()).as(v).isEqualTo("AMOUNT_INVALID");
      assertThat(body(r).get("reason").asString()).as(v).isEqualTo("FORMAT");
    }
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", ib)).as("写法不对：没有调账单").isEqualTo(tx0);
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    // crm-accept-fix#1 🟢1：列表关键字按"deal 号:IB 号"前半段找时，_ % 按字面（转义符 !）：把 deal 号最后一位换成 _ 搜不到，整号照旧搜得到
    assertThat(list(f1, deal.substring(0, deal.length() - 1) + "_").get("items").size()).as("_ 不当通配").isZero();
    assertThat(list(f1, deal).get("items").size()).isOne();
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    long trader = customer("0", "10.00", null);
    Map<String, Object> other = new HashMap<>(claw);
    other.put("customerNo", customerNo(trader));
    post("/api/admin/funds/adjustments", f1, other).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(balance(trader, Wallets.COMMISSION)).as("别的客户不被扣").isEqualByComparingTo("10.00");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", trader)).isZero();
    JsonNode cb = list(f1, deal).get("items").get(0).get("clawback");
    assertThat(cb.get("max").decimalValue()).isEqualByComparingTo("6.00");
    assertThat(cb.get("exact").asBoolean()).isTrue();

    long adj = body(post("/api/admin/funds/adjustments", f1, claw).andExpect(status().isOk())).get("id").asLong();
    assertThat(diffStatus(d)).isEqualTo("WAITING_ADJUSTMENT");
    assertThat(jdbc.queryForObject("SELECT adjustment_fund_tx_id FROM recon_diff WHERE id = ?", Long.class, d)).isEqualTo(adj);
    assertThat(jdbc.queryForObject("SELECT wait_since_utc FROM recon_diff WHERE id = ?", LocalDateTime.class, d)).isNotNull();
    JsonNode row = list(f1, deal).get("items").get(0);
    assertThat(row.get("status").asString()).isEqualTo("WAITING_ADJUSTMENT");
    assertThat(row.get("actions").size()).as("等调账时这一行没有按钮").isZero();

    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/approve", f2).andExpect(status().isOk());

    assertThat(balance(ib, Wallets.COMMISSION)).as("佣金钱包 10.00 − 6.00").isEqualByComparingTo("4.00");
    assertThat(balance(ib, Wallets.MAIN)).as("主钱包不动").isEqualByComparingTo("20.00");
    assertThat(jdbc.queryForMap("SELECT type, status, amount, wallet_kind FROM fund_tx WHERE id = ?", adj))
        .containsEntry("type", "ADJUSTMENT").containsEntry("status", "DONE").containsEntry("wallet_kind", "COMMISSION");
    Map<String, Object> h = jdbc.queryForMap("SELECT status, handle_method, handled_by, handle_fund_tx_id FROM recon_diff WHERE id = ?", d);
    assertThat(h.get("status")).isEqualTo("DONE");
    assertThat(h.get("handle_method")).isEqualTo("CLAWBACK");
    assertThat(((Number) h.get("handled_by")).longValue()).isEqualTo(f1.id());
    assertThat(((Number) h.get("handle_fund_tx_id")).longValue()).isEqualTo(adj);
  }

  @Test
  @DisplayName("#115 审查 🟡1 仓储层：beginAdjustment 的条件更新自己挡 ib_id 为空的成交差异（不经调账服务的事务外检查）——整笔一条 0 行、状态和等调账时刻不变；"
      + "同一形状带 ib_id 的对照能进等调账（证明挡住的就是 ib_id 这一条件）")
  void 仓储层条件更新挡住没有IB的成交差异() throws Exception {
    Who f1 = who("fn", "财务F1");
    long trader = customer("0", "0", null);
    long ib = ibNode(trader);
    for (String type : List.of(ReconDiffs.DEAL_MISSING, ReconDiffs.VOLUME_MISMATCH)) {
      String whole = ref("80020");
      diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, type, whole, trader, null, new BigDecimal("6.00"), null, null,
          "整笔一条", 5100003L, 10_000L, ReconDiffs.VOLUME_MISMATCH.equals(type) ? 5_000L : null, null));
      long noIb = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = ? AND ref_no = ?", Long.class, type, whole);
      String perIb = ref("80021") + ":" + ib;
      diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, type, perIb, trader, null, new BigDecimal("6.00"), null, null,
          "按 IB 拆", 5100003L, 10_000L, ReconDiffs.VOLUME_MISMATCH.equals(type) ? 5_000L : null, ib));
      long withIb = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = ? AND ref_no = ?", Long.class, type, perIb);
      // 直接把两条都改成本人领取（仓储层用例，不走领取接口）
      jdbc.update("UPDATE recon_diff SET status = 'PROCESSING', claimed_by = ?, claimed_at_utc = UTC_TIMESTAMP(3) WHERE id IN (?, ?)", f1.id(), noIb, withIb);
      assertThat(diffs.beginAdjustment(noIb, trader, f1.id())).as(type + " 没有 ib_id：0 行").isFalse();
      assertThat(jdbc.queryForObject("SELECT CONCAT_WS(' ', status, wait_since_utc IS NULL) FROM recon_diff WHERE id = ?", String.class, noIb))
          .isEqualTo("PROCESSING 1");
      assertThat(diffs.beginAdjustment(withIb, trader, f1.id())).as(type + " 有 ib_id：对照").isTrue();
      assertThat(diffStatus(withIb)).isEqualTo(ReconDiffs.WAITING_ADJUSTMENT);
    }
  }

  @Test
  @DisplayName("#114 审查：整笔一条（ib_id 为空）的成交差异，交易员本人也是 IB、佣金钱包有钱 → 不能扣回（400 DIFF_NO_IB，钱包不动、没有调账单），只能核实后标已处理；"
      + "成交量变大（IB 少拿了）不是扣回，也只能核实后标已处理")
  void 整笔一条不能扣回交易员() throws Exception {
    Who f1 = who("fn", "财务F1");
    long trader = customer("0", "10.00", null);
    ibNode(trader);
    String deal = ref("80010");
    // 防御：即使整笔一条带了金额，没有 ib_id 也不扣
    diffs.record(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, ReconDiffs.DEAL_MISSING, deal, trader, null, new BigDecimal("6.00"),
        null, null, "整笔一条", 5100002L, 10_000L, null));
    long whole = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = 'DEAL_MISSING' AND ref_no = ?", Long.class, deal);
    post(BASE + "/" + whole + "/claim", f1).andExpect(status().isOk());
    JsonNode row = list(f1, deal).get("items").get(0);
    assertThat(row.get("actions").toString()).contains("close").doesNotContain("clawback");
    assertThat(row.get("clawback").isNull()).isTrue();
    long a0 = allAudits();
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customerNo(trader), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("6.00"), "source", "CLAWBACK", "reconDiffId", whole, "reason", "扣回")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("DIFF_NO_IB"));
    assertThat(allAudits()).isEqualTo(a0);
    assertThat(balance(trader, Wallets.COMMISSION)).as("交易员也是 IB：佣金钱包不动").isEqualByComparingTo("10.00");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", trader)).as("没有调账单").isZero();
    assertThat(diffStatus(whole)).isEqualTo("PROCESSING");
    // 条件更新本身也挡（不经事务外的检查）：整笔一条进不了等调账
    assertThat(diffs.beginAdjustment(whole, trader, f1.id())).isFalse();
    assertThat(diffStatus(whole)).isEqualTo("PROCESSING");
    post(BASE + "/" + whole + "/close", f1, Map.of("reason", "整笔没有人拿佣金")).andExpect(status().isOk());
    assertThat(diffStatus(whole)).isEqualTo("DONE");

    long ib = customer("0", "10.00", null);
    long up = ibDiff(ReconDiffs.VOLUME_MISMATCH, ref("80011"), ib, "1.00", 10_000L, 20_000L);
    post(BASE + "/" + up + "/claim", f1).andExpect(status().isOk());
    String upRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE id = ?", String.class, up);
    assertThat(list(f1, upRef).get("items").get(0).get("actions").toString()).contains("close").doesNotContain("clawback");
    long a1 = allAudits();
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customerNo(ib), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("0.50"), "source", "CLAWBACK", "reconDiffId", up, "reason", "扣回")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("DIFF_NO_AMOUNT"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(balance(ib, Wallets.COMMISSION)).isEqualByComparingTo("10.00");
    // 处理原因里的钱包地址：差异页上只留前 6 后 4（LB-11，crm-scope-fix#3，#283 审查 🟡2），库里原文不动
    String why = "成交量变大，IB 没多拿；IB 报的地址 0x52908400098527886E0F7030069857D2E4169EE7";
    post(BASE + "/" + up + "/close", f1, Map.of("reason", why)).andExpect(status().isOk());
    assertThat(diffStatus(up)).isEqualTo("DONE");
    assertThat(list(f1, upRef).get("items").get(0).get("handleReason").asString()).isEqualTo("成交量变大，IB 没多拿；IB 报的地址 0x5290…9EE7");
    assertThat(jdbc.queryForObject("SELECT handle_reason FROM recon_diff WHERE id = ?", String.class, up)).isEqualTo(why);
  }

  @Test
  @DisplayName("调账驳回 / 撤回 → 差异回待处理、领取人清空，别人可以再领取；整笔一条（没有佣金明细）的成交差异发起扣回 400，只能核实后标已处理")
  void 驳回撤回回待处理可再领取() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long ib = customer("0", "10.00", null);
    String deal = ref("80002");
    // 成交量 3 手 → 1 手：这个 IB 按 3 手拿了 3.00（整笔，不是差额），扣回预填 3.00 × 2/3 = 2.00，不能超过 3.00
    long d = ibDiff(ReconDiffs.VOLUME_MISMATCH, deal, ib, "3.00", 30_000L, 10_000L);
    post(BASE + "/" + d + "/claim", f1).andExpect(status().isOk());
    Map<String, Object> claw = Map.of("customerNo", customerNo(ib), "walletKind", "COMMISSION", "direction", "SUBTRACT", "amount", new BigDecimal("2.00"),
        "source", "CLAWBACK", "reconDiffId", d, "reason", "成交量变了");
    JsonNode cb = list(f1, deal).get("items").get(0).get("clawback");
    assertThat(cb.get("suggested").decimalValue()).isEqualByComparingTo("2.00");
    assertThat(cb.get("max").decimalValue()).isEqualByComparingTo("3.00");
    assertThat(cb.get("exact").asBoolean()).isFalse();
    Map<String, Object> over = new HashMap<>(claw);
    over.put("amount", new BigDecimal("3.01"));
    long a9 = allAudits();
    post("/api/admin/funds/adjustments", f1, over).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DIFF_AMOUNT"));
    assertThat(allAudits()).isEqualTo(a9);
    assertThat(diffStatus(d)).as("超过这个 IB 拿的佣金被拒：还是处理中").isEqualTo("PROCESSING");
    long adj = body(post("/api/admin/funds/adjustments", f1, claw).andExpect(status().isOk())).get("id").asLong();
    long aid = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj));
    post("/api/admin/approvals/" + aid + "/claim", f2).andExpect(status().isOk());
    post("/api/admin/approvals/" + aid + "/reject", f2, Map.of("reason", "金额要再核")).andExpect(status().isOk());
    Map<String, Object> r = jdbc.queryForMap("SELECT status, claimed_by, adjustment_fund_tx_id, wait_since_utc FROM recon_diff WHERE id = ?", d);
    assertThat(r.get("status")).isEqualTo("OPEN");
    assertThat(r.get("claimed_by")).isNull();
    assertThat(r.get("adjustment_fund_tx_id")).isNull();
    assertThat(r.get("wait_since_utc")).isNull();
    assertThat(balance(ib, Wallets.COMMISSION)).isEqualByComparingTo("10.00");

    // 别人再领取、再发起，发起人撤回 → 同样回待处理
    post(BASE + "/" + d + "/claim", f2).andExpect(status().isOk());
    long adj2 = body(post("/api/admin/funds/adjustments", f2, claw).andExpect(status().isOk())).get("id").asLong();
    long aid2 = jdbc.queryForObject("SELECT id FROM approval WHERE ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, String.valueOf(adj2));
    post("/api/admin/approvals/" + aid2 + "/withdraw", f2, Map.of("reason", "先不扣")).andExpect(status().isOk());
    assertThat(diffStatus(d)).isEqualTo("OPEN");

    // 整笔一条（没有佣金明细，crm_amount 为空、客户是交易员）：不能扣回，核实后标已处理
    long trader = customer("0", "0", null);
    long whole = diff(ReconDiffs.DEAL_MISSING, ref("80003"), trader, null, null);
    post(BASE + "/" + whole + "/claim", f1).andExpect(status().isOk());
    long a0 = allAudits();
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customerNo(trader), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("1.00"), "source", "CLAWBACK", "reconDiffId", whole, "reason", "x")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("DIFF_NO_IB"));
    assertThat(allAudits()).isEqualTo(a0);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", trader)).as("没有调账单").isZero();
    assertThat(diffStatus(whole)).isEqualTo("PROCESSING");
    post(BASE + "/" + whole + "/close", f1, Map.of("reason", "这笔没有人拿佣金，核实无影响")).andExpect(status().isOk());
    assertThat(jdbc.queryForMap("SELECT status, handle_method FROM recon_diff WHERE id = ?", whole))
        .containsEntry("status", "DONE").containsEntry("handle_method", "CLOSE");
    assertThat(audits(whole, "核实后标已处理对账差异")).isEqualTo(1);
  }

  @Test
  @DisplayName("\"crm 没有这个账号\"、（crm-deal-conflict#1）\"同一 deal 号内容不同\"核实后标已处理（Q4 A，原因必填、只记录）；没领取的、别人领取的不能认领 / 标已处理（409，不改）")
  void 没领取别人领取的不能处理() throws Exception {
    Who f1 = who("fn", "财务F1");
    Who f2 = who("fn", "财务F2");
    long unknown = diff(ReconDiffs.UNKNOWN_LOGIN, ref("5100999"), null, null, null);
    long a0 = allAudits();
    post(BASE + "/" + unknown + "/close", f1, Map.of("reason", "测试号")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(allAudits()).isEqualTo(a0);
    assertThat(diffStatus(unknown)).as("没领取的不能标已处理").isEqualTo("OPEN");
    post(BASE + "/" + unknown + "/claim", f1).andExpect(status().isOk());
    long a1 = allAudits();
    post(BASE + "/" + unknown + "/close", f2, Map.of("reason", "测试号")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(unknown)).isEqualTo("PROCESSING");
    post(BASE + "/" + unknown + "/release", f2).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(unknown)).isEqualTo("PROCESSING");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM recon_diff WHERE id = ?", Long.class, unknown)).as("别人放不回").isEqualTo(f1.id());
    post(BASE + "/" + unknown + "/close", f1, Map.of("reason", " ")).andExpect(status().isBadRequest());
    assertThat(allAudits()).isEqualTo(a1);
    assertThat(diffStatus(unknown)).isEqualTo("PROCESSING");
    post(BASE + "/" + unknown + "/close", f1, Map.of("reason", "MT5 那边的内部测试号")).andExpect(status().isOk());
    assertThat(diffStatus(unknown)).isEqualTo("DONE");

    // crm-deal-conflict#1：同一 deal 号内容不同（不涉及钱）也是核实后标已处理；列表回两边内容的说明，领取后动作里有 close、没有扣回
    String conflictRef = ref("880099");
    diffs.recordWithoutCustomer(new ReconDiffs.NewDiff(LocalDate.of(2026, 12, 8), ReconDiffs.PARTY_MT5, ReconDiffs.DEAL_CONFLICT, conflictRef, null, null, null,
        null, null, "同一 deal 号内容不同（登录号）。crm 副本：登录号 1；MT5 这次给的：登录号 2", 1L, 10_000L, 10_000L));
    long conflict = jdbc.queryForObject("SELECT id FROM recon_diff WHERE diff_type = 'DEAL_CONFLICT' AND ref_no = ?", Long.class, conflictRef);
    JsonNode cRow = list(f1, conflictRef).get("items").get(0);
    assertThat(cRow.get("type").asString()).isEqualTo("DEAL_CONFLICT");
    assertThat(cRow.get("detail").asString()).contains("crm 副本：登录号 1").contains("MT5 这次给的：登录号 2");
    post(BASE + "/" + conflict + "/claim", f1).andExpect(status().isOk());
    assertThat(list(f1, conflictRef).get("items").get(0).get("actions").toString()).contains("close").doesNotContain("clawback", "acknowledge");
    post(BASE + "/" + conflict + "/close", f1, Map.of("reason", "MT5 重置后成交号从头数，核实不影响佣金")).andExpect(status().isOk());
    assertThat(diffStatus(conflict)).isEqualTo("DONE");

    long c = customer("100.00", "0", null);
    long bal = diff(ReconDiffs.MT5_NON_CRM_BALANCE, ref("90002"), c, null, "-20.00");
    post(BASE + "/" + bal + "/claim", f1).andExpect(status().isOk());
    long a2 = allAudits();
    post(BASE + "/" + bal + "/acknowledge", f2, Map.of("reason", "别人领取的")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("DIFF_NOT_MINE"));
    assertThat(diffStatus(bal)).as("别人领取的不能认领").isEqualTo("PROCESSING");
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'MT5_BALANCE'", c)).isZero();
    assertThat(allAudits()).isEqualTo(a2);
    post("/api/admin/funds/adjustments", f2, Map.of("customerNo", customerNo(c), "direction", "SUBTRACT", "amount", new BigDecimal("20.00"),
        "source", "CLAWBACK", "reconDiffId", bal, "reason", "别人领取的")).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DIFF_STATE"));
    assertThat(diffStatus(bal)).isEqualTo("PROCESSING");
    assertThat(allAudits()).isEqualTo(a2);
    assertThat(count("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ?", c)).as("别人领取的不能发起调账：没有调账单").isZero();
    // 领取人放回 → 待处理，然后认领一笔 −20.00 的：资金单金额 20.00、方向 SUBTRACT
    post(BASE + "/" + bal + "/release", f1).andExpect(status().isOk());
    assertThat(diffStatus(bal)).isEqualTo("OPEN");
    post(BASE + "/" + bal + "/claim", f2).andExpect(status().isOk());
    post(BASE + "/" + bal + "/acknowledge", f2, Map.of("reason", "MT5 后台扣了 20")).andExpect(status().isOk());
    assertThat(jdbc.queryForMap("SELECT amount, source FROM fund_tx WHERE customer_id = ? AND type = 'MT5_BALANCE'", c))
        .containsEntry("amount", new BigDecimal("20.00")).containsEntry("source", "SUBTRACT");
    assertThat(balance(c, Wallets.MAIN)).isEqualByComparingTo("100.00");
  }

  // ---------------------------------------------------------------- 并发

  @Test
  @DisplayName("两人同时领取同一条差异（闸门锁住差异行 + data_lock_waits）：一个成功、一个 409 DIFF_NOT_OPEN；领取人是成功的那个，只有一条领取审计")
  void 两人同时领取只一个成功() throws Exception {
    Who k1 = who("fn", "财务K1");
    Who k2 = who("fn", "财务K2");
    long d = diff(ReconDiffs.UNKNOWN_LOGIN, ref("5200001"), null, null, null);
    List<Res> r = race(GATE_DIFF, d, () -> post(BASE + "/" + d + "/claim", k1).andReturn(), () -> post(BASE + "/" + d + "/claim", k2).andReturn());
    assertThat(r).containsExactlyInAnyOrder(new Res(200, "OK"), new Res(409, "DIFF_NOT_OPEN"));
    long winner = r.get(0).status() == 200 ? k1.id() : k2.id();
    assertThat(diffStatus(d)).isEqualTo("PROCESSING");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM recon_diff WHERE id = ?", Long.class, d)).isEqualTo(winner);
    assertThat(audits(d, "领取对账差异")).isEqualTo(1);
  }

  // ---------------------------------------------------------------- 定时

  @Test
  @DisplayName("领取 30 分钟不动自动放回待处理（29 分钟不放）；等调账审批的不放")
  void 三十分钟释放等调账的不放() throws Exception {
    Who f1 = who("fn", "财务F1");
    long ib = customer("0", "10.00", null);
    long a = diff(ReconDiffs.UNKNOWN_LOGIN, ref("5300001"), null, null, null);
    long w = ibDiff(ReconDiffs.DEAL_MISSING, ref("80004"), ib, "2.00", 10_000L, null);
    post(BASE + "/" + a + "/claim", f1).andExpect(status().isOk());
    post(BASE + "/" + w + "/claim", f1).andExpect(status().isOk());
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customerNo(ib), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("2.00"), "source", "CLAWBACK", "reconDiffId", w, "reason", "扣回")).andExpect(status().isOk());
    clock.set(T0.plus(29, ChronoUnit.MINUTES));
    service.releaseExpired();
    assertThat(diffStatus(a)).isEqualTo("PROCESSING");
    clock.set(T0.plus(30, ChronoUnit.MINUTES));
    service.releaseExpired();
    assertThat(jdbc.queryForMap("SELECT status, claimed_by FROM recon_diff WHERE id = ?", a)).containsEntry("status", "OPEN").containsEntry("claimed_by", null);
    assertThat(diffStatus(w)).as("等调账的不参加 30 分钟释放").isEqualTo("WAITING_ADJUSTMENT");
    assertThat(jdbc.queryForObject("SELECT claimed_by FROM recon_diff WHERE id = ?", Long.class, w)).isEqualTo(f1.id());
  }

  @Test
  @DisplayName("AC-13-52：一条差异发现于 25 小时前未处理 → 列表标红、统计卡\"超 24 小时\"= 1（23 小时的不红）；等调账也照样标红")
  void AC_13_52_超24小时标红() throws Exception {
    Who f1 = who("fn", "财务F1");
    String tag = ref("RED");
    clock.set(T0.minus(25, ChronoUnit.HOURS));
    long old = diff(ReconDiffs.UNKNOWN_LOGIN, tag, null, null, null);
    clock.set(T0.minus(23, ChronoUnit.HOURS));
    long young = diff(ReconDiffs.UNKNOWN_LOGIN, ref("YOUNG"), null, null, null);
    clock.set(T0);
    JsonNode p = list(f1, tag);
    assertThat(p.get("items").get(0).get("id").asLong()).isEqualTo(old);
    assertThat(p.get("items").get(0).get("overdue").asBoolean()).isTrue();
    assertThat(p.get("stats").get("overdue").asLong()).isEqualTo(1);
    assertThat(p.get("stats").get("open").asLong()).isEqualTo(1);
    String youngRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE id = ?", String.class, young);
    JsonNode y = list(f1, youngRef);
    assertThat(y.get("items").get(0).get("overdue").asBoolean()).isFalse();
    assertThat(y.get("stats").get("overdue").asLong()).isZero();
  }

  @Test
  @DisplayName("停在等调账审批超过 3 天：每天给有 ZJ-06 的财务一条站内信（同一天不重复，第二天再一条）；首页待办\"等调账超过 3 天\"；没到 3 天的不提醒")
  void 等调账超三天每天提醒() throws Exception {
    Who f1 = who("fn", "财务F1");
    long ib = customer("0", "10.00", null);
    long w = ibDiff(ReconDiffs.DEAL_MISSING, ref("80005"), ib, "1.00", 10_000L, null);
    post(BASE + "/" + w + "/claim", f1).andExpect(status().isOk());
    post("/api/admin/funds/adjustments", f1, Map.of("customerNo", customerNo(ib), "walletKind", "COMMISSION", "direction", "SUBTRACT",
        "amount", new BigDecimal("1.00"), "source", "CLAWBACK", "reconDiffId", w, "reason", "扣回")).andExpect(status().isOk());
    String notices = "SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ? AND event_code = 'RC-WAIT' AND object_id = ?";
    clock.set(T0.plus(71, ChronoUnit.HOURS));
    service.remindWaiting();
    assertThat(count(notices, f1.id(), String.valueOf(w))).as("没到 3 天").isZero();
    clock.set(T0.plus(73, ChronoUnit.HOURS));
    assertThat(service.remindWaiting()).as("到 3 天：提醒（库里别的用例留下的等调账也可能一起到期，至少这一条）").isPositive();
    // 同一天第二轮：reminded_day 已是今天，一条都不算（站内信的 sourceKey 也带日子，是第二道闸；这里核对第一道）
    assertThat(service.remindWaiting()).as("同一天第二轮不再提醒").isZero();
    assertThat(count(notices, f1.id(), String.valueOf(w))).as("同一天只一条").isEqualTo(1);
    f1 = relogin(f1);
    assertThat(getOk("/api/admin/home/todos", f1).toString()).contains("RECON_WAIT");
    JsonNode p = list(f1, jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE id = ?", String.class, w));
    assertThat(p.get("items").get(0).get("waitOver3d").asBoolean()).isTrue();
    assertThat(p.get("stats").get("waitOver3d").asLong()).isEqualTo(1);
    clock.set(T0.plus(97, ChronoUnit.HOURS));
    assertThat(service.remindWaiting()).as("第二天再提醒").isPositive();
    assertThat(count(notices, f1.id(), String.valueOf(w))).as("第二天再一条").isEqualTo(2);
  }

  // ---------------------------------------------------------------- 权限、数据范围

  @Test
  @DisplayName("反例：没有 ZJ-06 的人点领取 / 认领 → 403 + 各记一条\"越权访问\"；没有 ZJ-09 的看列表 403；只看自己客户的人看不到、领不到别人客户的差异（404 + 越权审计），"
      + "也看不到没有客户的差异")
  void 权限和数据范围() throws Exception {
    Who viewer = inRole("ALL", List.of("ZJ-09"));
    long c = customer("0", "0", null);
    long d = diff(ReconDiffs.MT5_NON_CRM_BALANCE, ref("90003"), c, null, "5.00");
    long before = overreach(viewer);
    getOk(BASE, viewer);
    post(BASE + "/" + d + "/claim", viewer).andExpect(status().isForbidden());
    post(BASE + "/" + d + "/acknowledge", viewer, Map.of("reason", "x")).andExpect(status().isForbidden());
    assertThat(overreach(viewer)).isEqualTo(before + 2);
    assertThat(diffStatus(d)).isEqualTo("OPEN");

    Who nobody = inRole("ALL", List.of("KH-01"));
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(nobody.c())).andExpect(status().isForbidden());

    Who own = inRole("OWN", List.of("ZJ-06", "ZJ-09"));
    long mine = customer("0", "0", own.id());
    String tag = ref("90004");
    long dMine = diff(ReconDiffs.MT5_NON_CRM_BALANCE, tag, mine, null, "5.00");
    long noCustomer = diff(ReconDiffs.UNKNOWN_LOGIN, ref("5400001"), null, null, null);
    assertThat(list(own, tag).get("total").asLong()).isEqualTo(1);
    String otherRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE id = ?", String.class, d);
    assertThat(list(own, otherRef).get("total").asLong()).as("别人客户的看不到").isZero();
    String noCustRef = jdbc.queryForObject("SELECT ref_no FROM recon_diff WHERE id = ?", String.class, noCustomer);
    assertThat(list(own, noCustRef).get("total").asLong()).as("没有客户的也看不到").isZero();
    long b2 = overreach(own);
    post(BASE + "/" + d + "/claim", own).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RECON_DIFF_NOT_FOUND"));
    post(BASE + "/" + noCustomer + "/claim", own).andExpect(status().isNotFound());
    post(BASE + "/999999999/claim", own).andExpect(status().isNotFound());
    assertThat(overreach(own)).as("两条存在的各一条越权审计，不存在的不记").isEqualTo(b2 + 2);
    assertThat(diffStatus(d)).isEqualTo("OPEN");
    post(BASE + "/" + dMine + "/claim", own).andExpect(status().isOk());
  }

  // ---------------------------------------------------------------- 对账批次（#115 审查 🔴1：W⑬-1 第 3 步看批次"MT5：一致 N、差异 M"，点进去看这一批的差异）

  @org.springframework.beans.factory.annotation.Value("${spring.datasource.url}")
  String dbUrl;
  @org.springframework.beans.factory.annotation.Value("${spring.flyway.user}")
  String migrateUser;
  @org.springframework.beans.factory.annotation.Value("${spring.flyway.password:}")
  String migratePassword;

  /** 插一行真批次（同 B6-2 日对账写的形状） */
  void batch(LocalDate d, String party, String status, int match, int diff, String error) {
    jdbc.update("INSERT INTO recon_batch (server_day, party, status, match_count, diff_count, coverage_done, coverage_total, attempt, started_utc, ended_utc, error)"
        + " VALUES (?, ?, ?, ?, ?, ?, NULL, 1, ?, ?, ?)", java.sql.Date.valueOf(d), party, status, match, diff, match + diff,
        LocalDateTime.of(2026, 12, 9, 0, 21, 5), "RUNNING".equals(status) ? null : LocalDateTime.of(2026, 12, 9, 0, 21, 9), error);
  }

  /** 用迁移账号删这两天的批次、差异（运行账号没有 DELETE） */
  void clearBatches(LocalDate from, LocalDate to) throws Exception {
    try (java.sql.Connection c = java.sql.DriverManager.getConnection(dbUrl, migrateUser, migratePassword)) {
      for (String t : List.of("recon_batch", "recon_diff")) {
        try (java.sql.PreparedStatement ps = c.prepareStatement("DELETE FROM " + t + " WHERE server_day BETWEEN ? AND ?")) {
          ps.setDate(1, java.sql.Date.valueOf(from));
          ps.setDate(2, java.sql.Date.valueOf(to));
          ps.executeUpdate();
        }
      }
    }
  }

  static String rowText(JsonNode r) {
    List<String> out = new java.util.ArrayList<>();
    for (String k : List.of("serverDay", "party", "status", "matchCount", "diffCount", "unhandled", "attempt", "error")) {
      out.add(r.get(k).isNull() ? "null" : r.get(k).asText());
    }
    return String.join(" ", out);
  }

  @Test
  @DisplayName("#115 审查 🔴1 对账批次：GET /recon/batches 列真批次行（按服务器日倒序、同一天 TOPUP 在 MT5 前），一致 / 差异 / 未处理条数、失败原因、时刻；"
      + "游标翻到下一行；点一批 → 差异列表按对账日 + 对账方只出这一批的（含已处理、不受默认近 30 天限制）；对账日和发现日期同时给 400；"
      + "只看自己客户的人：一致 / 差异条数、失败原因为空，未处理只数自己客户的；没有 ZJ-09 → 403")
  void 对账批次列表和点进差异() throws Exception {
    Who f1 = who("fn", "财务F1");
    // 排在所有用例（含契约测试 2100 年前后的批次）最前：2400 年起，每次运行错开
    LocalDate d1 = LocalDate.of(2400 + (int) (System.nanoTime() % 500), 3, 10);
    LocalDate d2 = d1.plusDays(1);
    clearBatches(d1, d2);
    try {
      batch(d1, ReconDiffs.PARTY_MT5, "DONE", 3, 3, null);
      batch(d1, ReconDiffs.PARTY_TOPUP, "DONE", 5, 0, null);
      batch(d2, ReconDiffs.PARTY_MT5, "FAILED", 0, 0, "整天补拉还没完成：没有完成标记");
      Who own = inRole("OWN", List.of("ZJ-09"));
      long mine = customer("0", "0", own.id());
      long other = customer("0", "0", null);
      String r1 = ref("70001");
      String r2 = ref("70002");
      String r3 = ref("70003");
      for (Object[] x : List.of(new Object[] {r1, mine}, new Object[] {r2, other}, new Object[] {r3, other})) {
        diffs.record(new ReconDiffs.NewDiff(d1, ReconDiffs.PARTY_MT5, ReconDiffs.MT5_MISSING, (String) x[0], (Long) x[1], null, new BigDecimal("50.00"), null, null,
            "批次用例"));
      }
      jdbc.update("UPDATE recon_diff SET status = 'DONE' WHERE ref_no = ?", r3);
      // 别的对账日的同类差异：点 d1 那批不出它
      diffs.record(new ReconDiffs.NewDiff(d2, ReconDiffs.PARTY_MT5, ReconDiffs.MT5_MISSING, ref("70004"), other, null, new BigDecimal("1.00"), null, null, "别的日子"));

      JsonNode page = getOk("/api/admin/recon/batches?size=10", f1);
      List<String> top = new java.util.ArrayList<>();
      for (int i = 0; i < 3; i++) top.add(rowText(page.get("items").get(i)));
      assertThat(top).containsExactly(
          d2 + " MT5 FAILED 0 0 1 1 整天补拉还没完成：没有完成标记",
          d1 + " TOPUP DONE 5 0 0 1 null",
          d1 + " MT5 DONE 3 3 2 1 null");
      assertThat(page.get("items").get(2).get("endedAt").asText()).startsWith("2026-12-09T00:21:09");
      long dbTotal = count("SELECT COUNT(*) FROM recon_batch");
      assertThat(page.get("total").asLong()).isEqualTo(dbTotal);
      assertThat(page.get("stats").get("failed").asLong()).isEqualTo(count("SELECT COUNT(*) FROM recon_batch WHERE status = 'FAILED'"));
      // 游标：d1 TOPUP 之后是 d1 MT5
      long ms = d1.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli();
      assertThat(rowText(getOk("/api/admin/recon/batches?size=10&after=" + ms + "_2", f1).get("items").get(0))).isEqualTo(d1 + " MT5 DONE 3 3 2 1 null");
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/admin/recon/batches?after=" + (ms + 1) + "_2").with(r -> {
        r.setRemoteAddr(OFFICE_IP);
        return r;
      }).cookie(f1.c())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_PAGE"));

      // 点进 d1 MT5：只这一批的三条（含已处理的），不出 d2 的
      JsonNode drill = getOk(BASE + "?size=50&day=" + d1 + "&party=MT5", f1);
      List<String> refs = new java.util.ArrayList<>();
      drill.get("items").forEach(r -> refs.add(r.get("refNo").asText()));
      assertThat(refs).containsExactlyInAnyOrder(r1, r2, r3);
      assertThat(drill.get("stats").get("diffs").asLong()).isEqualTo(3);
      assertThat(drill.get("stats").get("open").asLong()).isEqualTo(2);
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + "?day=" + d1 + "&from=" + d1).with(r -> {
        r.setRemoteAddr(OFFICE_IP);
        return r;
      }).cookie(f1.c())).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));

      // 只看自己客户的：总数不给，未处理只数自己客户的那一条
      JsonNode ownPage = getOk("/api/admin/recon/batches?size=10", own);
      List<String> ownTop = new java.util.ArrayList<>();
      for (int i = 0; i < 3; i++) ownTop.add(rowText(ownPage.get("items").get(i)));
      assertThat(ownTop).containsExactly(d2 + " MT5 FAILED null null 0 1 null", d1 + " TOPUP DONE null null 0 1 null", d1 + " MT5 DONE null null 1 1 null");
      JsonNode ownDrill = getOk(BASE + "?size=50&day=" + d1 + "&party=MT5", own);
      assertThat(ownDrill.get("total").asLong()).isEqualTo(1);
      assertThat(ownDrill.get("items").get(0).get("refNo").asText()).isEqualTo(r1);

      Who nobody = inRole("ALL", List.of("KH-01"));
      long before = overreach(nobody);
      mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/admin/recon/batches").with(r -> {
        r.setRemoteAddr(OFFICE_IP);
        return r;
      }).cookie(nobody.c())).andExpect(status().isForbidden());
      assertThat(overreach(nobody)).isEqualTo(before + 1);
    } finally {
      clearBatches(d1, d2);
    }
  }

  /** 时钟拨过之后重新登录（会话空闲失效） */
  Who relogin(Who w) throws Exception {
    return new Who(w.s(), login(w.s(), OFFICE_IP));
  }

  static Instant at(Instant t) {
    return t;
  }
}
