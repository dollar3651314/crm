package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * 后台资金管理「全部流水」「入金」（L2，crm-funds-list#1 C、D）：{@code GET /api/admin/funds/ledger}、{@code /{id}}。
 * 统计卡按筛选后的全部结果算（LB-3）、类型 / 状态 / 关键字筛选、游标翻页不重不漏、数据范围（销售只看名下客户）、默认近 30 天和 12 个月上限（LB-2）、
 * 入金行的实付 / 入账 / 差额和同号不同额待财务、详情按字段、没有 ZJ-01 的 403。
 * 共用库里别的类也有资金单：看全部范围的人一律带"客户号"关键字，只看本类造的那位客户。
 */
class AdminFundLedgerTest extends ApprovalTestSupport {
  static LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    TestRows.deleteSince(marks);
  }

  long seq;
  final String tag = Long.toString(System.nanoTime() % 1_000_000_000L, 36).toUpperCase();

  long customer(Long salesId, String name) {
    String no = "L" + tag + (++seq);
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, email, email, name, salesId);
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  String noOf(long customerId) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, customerId);
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  /** 插一张资金单，返回 id；cols / vals 是额外的列 */
  long tx(long customer, String type, String status, String amount, int minutesAgo, String cols, Object... vals) {
    String no = type.substring(0, 3) + "-" + tag + "-" + (++seq);
    LocalDateTime at = now().minusMinutes(minutesAgo);
    List<Object> args = new ArrayList<>(List.of(no, type, status, customer, amount));
    args.addAll(List.of(vals));
    args.add(at);
    args.add(at);
    String extra = cols.isEmpty() ? "" : ", " + cols;
    String marks = cols.isEmpty() ? "" : ", ?".repeat(cols.split(",").length);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount" + extra + ", created_at, updated_at) VALUES (?,?,?,?,?" + marks + ",?,?)",
        args.toArray());
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  String txNo(long id) {
    return jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, id);
  }

  /** 自建角色（指定数据范围和权限点）的一位员工 */
  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管L" + tag);
    long role = body(post("/api/admin/roles", sa, Map.of("name", "流水" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "流水员工" + tag);
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  record Seed(long a, long b, long dep, long reversedDep, long wdDone, long w2m, long parent, String event, String payout, String deal) {}

  Seed seed(Long salesOfA) {
    long a = customer(salesOfA, "流水客户甲" + tag);
    long b = customer(null, "流水客户乙" + tag);
    String event = "EVT-" + tag;
    String payout = "PO-" + tag;
    String deal = "9" + (System.nanoTime() % 1_000_000_000L);
    long dep = tx(a, "DEPOSIT", "RECEIVED", "100.00", 1, "paid_raw, paid_amount, provider, provider_event_id, to_chain", "100.004", "100.00", "TOPUP", event, "TRC20");
    jdbc.update("INSERT INTO provider_callback (event_id, callback_type, verify_result, handle_result, fund_tx_id, customer_id, paid_amount, raw_body, received_at_utc, finance_status)"
        + " VALUES (?, 'deposit', 'VALID', 'DIFFERENT_AMOUNT', ?, ?, 120.00, '{}', ?, 'PENDING')", event, dep, a, now());
    long reversedDep = tx(a, "DEPOSIT", "RECEIVED", "50.00", 2, "reversed", 1);
    long wdDone = tx(a, "WITHDRAW", "DONE", "30.00", 3, "payout_no, to_chain", payout, "TRC20");
    tx(a, "WITHDRAW", "PAYING", "20.00", 4, "");
    tx(a, "WITHDRAW", "REJECTED", "10.00", 5, "");
    long w2m = tx(a, "WALLET_TO_MT5", "DONE", "40.00", 6, "login, mt5_deal", 5100001L, deal);
    long parent = tx(a, "TRANSFER_PARENT", "DONE", "25.00", 7, "login, to_login", 5100001L, 5100002L);
    tx(a, "TRANSFER_CHILD", "DONE", "25.00", 7, "parent_tx_id, login, leg", parent, 5100001L, 1);
    tx(a, "ADJUSTMENT", "DONE", "3.00", 8, "wallet_kind, adj_direction, reason", "MAIN", "SUBTRACT", "扣回");
    tx(a, "MT5_BALANCE", "DONE", "7.00", 9, "source, reason", "SUBTRACT", "MT5 后台减余额");
    for (int i = 0; i < 3; i++) tx(a, "MT5_TO_WALLET", "DONE", "1.00", 10 + i, "login", 5100001L);
    tx(a, "DEPOSIT", "RECEIVED", "40.00", 40 * 24 * 60, "");
    tx(b, "DEPOSIT", "RECEIVED", "999.00", 1, "");
    return new Seed(a, b, dep, reversedDep, wdDone, w2m, parent, event, payout, deal);
  }

  @Test
  @DisplayName("AC-35-01 L2 全部流水：统计卡按筛选后的全部结果算（笔数、入金合计不含冲正、出金合计 = 已付款 + 付款中、净入金、按类型），不是只算这一页；"
      + "互转子单不单列；类型 / 状态 / 关键字（单号、客户号、客户姓名、TopUP 单号、付款单号、MT5 deal）筛选；游标翻页不重不漏")
  void ledger() throws Exception {
    Who fn = who("fn", "财务L" + tag);
    Seed s = seed(null);
    String q = "&q=" + noOf(s.a());
    JsonNode r = getOk("/api/admin/funds/ledger?size=10&span=30d" + q, fn);
    assertThat(r.get("total").asLong()).as("12 张：40 天前那张、子单、别人的不算").isEqualTo(12);
    JsonNode st = r.get("stats");
    assertThat(st.get("count").asLong()).isEqualTo(12);
    assertThat(st.get("depositSum").asString()).as("入金合计不含冲正").isEqualTo("100.00");
    assertThat(st.get("depositCount").asLong()).isEqualTo(1);
    assertThat(st.get("withdrawSum").asString()).as("出金合计 = 已付款 30 + 付款中 20，驳回的不算").isEqualTo("50.00");
    assertThat(st.get("net").asString()).isEqualTo("50.00");
    assertThat(st.get("from").asString()).isNotBlank();
    Map<String, String> byType = new java.util.LinkedHashMap<>();
    for (JsonNode t : st.get("byType")) byType.put(t.get("type").asString(), t.get("count").asLong() + "|" + t.get("amount").asString());
    assertThat(byType).containsExactly(Map.entry("DEPOSIT", "2|150.00"), Map.entry("WITHDRAW", "3|60.00"), Map.entry("WALLET_TO_MT5", "1|40.00"),
        Map.entry("MT5_TO_WALLET", "3|3.00"), Map.entry("TRANSFER_PARENT", "1|25.00"), Map.entry("ADJUSTMENT", "1|-3.00"), Map.entry("MT5_BALANCE", "1|-7.00"));

    // 翻页：10 + 2，不重不漏，统计卡第二页一样
    Set<String> seen = new HashSet<>();
    for (JsonNode it : r.get("items")) seen.add(it.get("txNo").asString());
    assertThat(r.get("items")).hasSize(10);
    JsonNode p2 = getOk("/api/admin/funds/ledger?size=10&span=30d" + q + "&after=" + r.get("next").asString(), fn);
    for (JsonNode it : p2.get("items")) assertThat(seen.add(it.get("txNo").asString())).as("不重复").isTrue();
    assertThat(seen).hasSize(12);
    assertThat(p2.get("next").isNull()).isTrue();
    assertThat(p2.get("stats").get("withdrawSum").asString()).isEqualTo("50.00");

    // 入金行：实付（回调原始金额）/ 入账 / 差额、同号不同额待财务
    JsonNode deps = getOk("/api/admin/funds/ledger?size=10&span=30d&type=DEPOSIT" + q, fn);
    assertThat(deps.get("total").asLong()).isEqualTo(2);
    JsonNode dep = deps.get("items").get(0);
    assertThat(dep.get("txNo").asString()).isEqualTo(txNo(s.dep()));
    assertThat(dep.get("paidAmount").asString()).isEqualTo("100.004");
    assertThat(dep.get("creditedAmount").asString()).isEqualTo("100.00");
    assertThat(dep.get("diffAmount").asString()).isEqualTo("0.004");
    assertThat(dep.get("pendingDiff").asLong()).isEqualTo(1);
    assertThat(dep.get("topupNo").asString()).isEqualTo(s.event());
    assertThat(dep.has("providerFee")).as("手续费不显示（FL-Q21）").isFalse();
    assertThat(getOk("/api/admin/funds/ledger?span=30d&type=DEPOSIT&status=REVERSED" + q, fn).get("total").asLong()).isEqualTo(1);
    assertThat(getOk("/api/admin/funds/ledger?span=30d&type=DEPOSIT&status=RECEIVED" + q, fn).get("total").asLong()).as("已到账 = 没冲正").isEqualTo(1);
    assertThat(getOk("/api/admin/funds/ledger?span=30d&status=REJECTED" + q, fn).get("total").asLong()).isEqualTo(1);
    JsonNode adj = getOk("/api/admin/funds/ledger?span=30d&type=ADJUSTMENT" + q, fn).get("items").get(0);
    assertThat(adj.get("amount").asString()).as("调账减少为负").isEqualTo("-3.00");

    // 关键字：各种单号精确找，客户姓名包含
    for (String k : List.of(txNo(s.wdDone()), s.event(), s.payout(), s.deal())) {
      JsonNode hit = getOk("/api/admin/funds/ledger?span=30d&q=" + k, fn);
      assertThat(hit.get("total").asLong()).as("按 " + k + " 找").isEqualTo(1);
    }
    assertThat(getOk("/api/admin/funds/ledger?span=30d&q=流水客户甲" + tag, fn)
        .get("total").asLong()).isEqualTo(12);
    assertThat(raw("/api/admin/funds/ledger?type=TRANSFER_CHILD", fn).getStatus()).as("子单不是可选类型").isEqualTo(400);
    long fnBefore = denials(fn);
    MockHttpServletResponse bad = raw("/api/admin/funds/ledger?status=NOPE", fn);
    assertThat(bad.getStatus()).isEqualTo(400);
    assertThat(bad.getContentAsString()).contains("BAD_FILTER").doesNotContain("items");
    assertThat(denials(fn)).as("坏筛选不是越权，不记越权访问").isEqualTo(fnBefore);
  }

  @Test
  @DisplayName("AC-35-02 L2 全部流水按建单时间：默认近 30 天（不带时间参数也是）；全部 = 最近 12 个月；自定义超过 12 个月 400 RANGE_TOO_LONG")
  void range() throws Exception {
    Who fn = who("fn", "财务R" + tag);
    Seed s = seed(null);
    String q = "&q=" + noOf(s.a());
    assertThat(getOk("/api/admin/funds/ledger?size=50" + q, fn).get("total").asLong()).as("不带时间 = 近 30 天").isEqualTo(12);
    JsonNode all = getOk("/api/admin/funds/ledger?size=50&span=all" + q, fn);
    assertThat(all.get("total").asLong()).isEqualTo(13);
    assertThat(all.get("stats").get("depositSum").asString()).isEqualTo("140.00");
    MockHttpServletResponse tooLong = raw("/api/admin/funds/ledger?from=2025-01-01&to=2026-12-09", fn);
    assertThat(tooLong.getStatus()).isEqualTo(400);
    assertThat(tooLong.getContentAsString()).contains("RANGE_TOO_LONG");
  }

  @Test
  @DisplayName("L2 全部流水的数据范围和权限：销售只看名下客户（别人的客户按关键字也找不到、详情 404 并记越权访问）；详情按字段（互转带子单）；没有 ZJ-01 的客服 403")
  void scopeAndDetail() throws Exception {
    Who sl = who("sl", "销售L" + tag);
    Who fn = who("fn", "财务D" + tag);
    Who cs = who("cs", "客服L" + tag);
    Seed s = seed(sl.id());
    // 销售：sl 有没有 ZJ-01 取自 /me；没有就只核 403（预置角色的分配不在本类断言）
    boolean slHas = false;
    for (JsonNode p : getOk("/api/admin/me", sl).get("perms")) if ("ZJ-01".equals(p.asString())) slHas = true;
    if (slHas) {
      assertThat(getOk("/api/admin/funds/ledger?span=30d&q=" + noOf(s.a()), sl).get("total").asLong()).isEqualTo(12);
      assertThat(getOk("/api/admin/funds/ledger?span=30d&q=" + noOf(s.b()), sl).get("total").asLong()).as("不是名下的客户").isZero();
    } else {
      assertThat(raw("/api/admin/funds/ledger?span=30d", sl).getStatus()).isEqualTo(403);
    }
    // 数据范围：自建一个只看本人范围、有 ZJ-01 的角色
    Who own = inRole("OWN", List.of("ZJ-01"));
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", own.id(), s.a());
    assertThat(getOk("/api/admin/funds/ledger?span=30d&q=" + noOf(s.a()), own).get("total").asLong()).isEqualTo(12);
    assertThat(getOk("/api/admin/funds/ledger?span=30d&q=" + noOf(s.b()), own).get("total").asLong()).as("别人的客户找不到").isZero();
    long bDep = jdbc.queryForObject("SELECT id FROM fund_tx WHERE customer_id = ?", Long.class, s.b());
    long before = denials(own);
    assertThat(raw("/api/admin/funds/ledger/" + bDep, own).getStatus()).isEqualTo(404);
    assertThat(denials(own)).as("越权看详情记一条").isEqualTo(before + 1);

    JsonNode d = getOk("/api/admin/funds/ledger/" + s.dep(), fn);
    assertThat(d.get("txNo").asString()).isEqualTo(txNo(s.dep()));
    assertThat(d.get("topupNo").asString()).isEqualTo(s.event());
    assertThat(d.get("paidAmount").asString()).isEqualTo("100.004");
    assertThat(d.get("pendingDiff").asLong()).isEqualTo(1);
    JsonNode par = getOk("/api/admin/funds/ledger/" + s.parent(), fn);
    assertThat(par.get("children")).hasSize(1);
    assertThat(par.get("toLogin").asLong()).isEqualTo(5100002L);

    long csBefore = denials(cs);
    MockHttpServletResponse denied = raw("/api/admin/funds/ledger?span=30d", cs);
    assertThat(denied.getStatus()).isEqualTo(403);
    assertThat(denied.getContentAsString()).doesNotContain("items");
    assertThat(denials(cs)).isEqualTo(csBefore + 1);
    MockHttpServletResponse deniedDetail = raw("/api/admin/funds/ledger/" + s.dep(), cs);
    assertThat(deniedDetail.getStatus()).isEqualTo(403);
    assertThat(deniedDetail.getContentAsString()).doesNotContain(txNo(s.dep()));
    assertThat(denials(cs)).isEqualTo(csBefore + 2);
  }

  @Test
  @DisplayName("crm-funds-list-review#1 🔴1 KH-06：全部流水详情的出金地址和出金详情同口径——自建角色只给 ZJ-01、没有 KH-06，整份详情里找不到完整地址、只有前 6 后 4；"
      + "财务（有 KH-06）看完整地址；列表不回地址")
  void 出金地址按KH06打码() throws Exception {
    Who zj = inRole("ALL", List.of("ZJ-01"));
    Who fn = who("fn", "财务A" + tag);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permission rp JOIN staff s ON s.role_id = rp.role_id WHERE s.id = ? AND rp.perm_code = 'KH-06'",
        Long.class, zj.id())).as("自建角色确实没有 KH-06").isZero();
    String addr = "TXYZledger" + tag + "abcdefghijklmnop";
    long c = customer(null, "地址客户" + tag);
    long wd = tx(c, "WITHDRAW", "DONE", "12.00", 1, "to_chain, to_address", "TRC20", addr);
    String masked = addr.substring(0, 6) + "…" + addr.substring(addr.length() - 4);

    MockHttpServletResponse d = raw("/api/admin/funds/ledger/" + wd, zj);
    assertThat(d.getStatus()).isEqualTo(200);
    assertThat(d.getContentAsString()).as("没有 KH-06：整份详情里没有完整地址").doesNotContain(addr);
    assertThat(JSON.readTree(d.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("address").asString()).isEqualTo(masked);

    assertThat(getOk("/api/admin/funds/ledger/" + wd, fn).get("address").asString()).as("有 KH-06 看完整地址").isEqualTo(addr);
    MockHttpServletResponse list = raw("/api/admin/funds/ledger?span=30d&q=" + txNo(wd), zj);
    assertThat(list.getStatus()).isEqualTo(200);
    assertThat(list.getContentAsString()).as("列表本来就不回地址").doesNotContain(addr).contains(txNo(wd));
  }
}
