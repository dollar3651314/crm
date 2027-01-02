package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.ServerTime;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 界面改版 PR2（crm-ui-refresh#7，《改版需求说明-后端展示项》第 1 节）：看板新增项经 HTTP 核口径、时间段、服务器日边界、数据范围。
 * 口径（DisplayMetrics）：Q1 今日返佣 = 今天成交的佣金明细合计（待结算、已结、未配返佣记 0 都算，按成交服务器日）；Q2 较昨日全天 / 上一个 7 天 / 上月同期，
 * 上一段 0 → null；Q3 本月 Top 5 IB 按 IB 本人那一层，并列按客户号升序。佣金按 IB 本人这个客户的归属销售分范围。
 * 入金走只增的业绩事件（删不掉，类结束清不掉），这里用出金、注册核时间段；入金的加法和出金走同一个 sum（HomeTodoService.sum），单测另核。
 */
class HomeDashboardPr2Test extends ApprovalTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.27";
  /** 服务器日 2027-01-20（冬令 GMT+2，服务器时间 12:00）：上月同期 = 2026-12-01～12-20，近 7 天 = 01-14～01-20，上一个 7 天 = 01-07～01-13 */
  static final Instant NOW = Instant.parse("2027-01-20T10:00:00Z");
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  String role(String scope, String... perms) {
    String code = "pr2-" + scope.toLowerCase() + "-" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?, ?, ?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, ?)", roleId(code), p);
    return code;
  }

  long customer(Instant createdAt, long salesId) {
    String n = "PR2" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source,"
        + " email_verified_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        n, n.toLowerCase() + "@example.test", n.toLowerCase() + "@example.test", "看板二期" + n, "x", "SG", "ACTIVE", salesId, "自然流量",
        Timestamp.from(createdAt), Timestamp.from(createdAt), Timestamp.from(createdAt));
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, n);
  }

  String customerNo(long id) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
  }

  long ib(long customer) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE', ?, ?)",
        customer, "P2" + SEQ.incrementAndGet(), LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 0));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customer);
  }

  void item(long ibNode, String amount, String status, String reason, LocalDate serverDay) {
    long deal = 900_000_000L + SEQ.incrementAndGet() % 90_000_000L;
    LocalDateTime t = LocalDateTime.ofInstant(ServerTime.dayStartUtc(serverDay), ZoneOffset.UTC).plusHours(1);
    jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, reason, status,"
        + " server_day, settle_day, time_utc) VALUES (?, ?, 1, 8123456, 'real\\\\p2', 'Forex', 'EURUSD', 10000, 6.00, ?, ?, ?, ?, ?, ?)",
        deal, ibNode, new BigDecimal(amount), reason, status, serverDay, serverDay.plusDays(1), t);
  }

  void withdrawDone(long customerId, String amount, Instant at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        "P2W" + SEQ.incrementAndGet(), customerId, new BigDecimal(amount), Timestamp.from(at), Timestamp.from(at));
  }

  void pendingAdjustments(int n, long customerId) {
    String tag = "APR-P2" + (SEQ.incrementAndGet() % 1_000_000) + "-";
    jdbc.update("INSERT INTO approval (approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status, deadline_at_utc, created_at)"
        + " WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < ?)"
        + " SELECT CONCAT(?, i), 'ADJUSTMENT', CONCAT('p2', i), '看板分布', JSON_OBJECT('customerId', ?), 'SYSTEM', NULL, '系统', 'PENDING',"
        + " TIMESTAMPADD(HOUR, 5, UTC_TIMESTAMP(3)), UTC_TIMESTAMP(3) FROM n", n, tag, customerId);
  }

  JsonNode dash(Cookie c, String span) throws Exception {
    return body(getAs("/api/admin/home/dashboard" + (span == null ? "" : "?span=" + span), IP, c).andExpect(status().isOk()));
  }

  static JsonNode card(JsonNode b, String key) {
    for (JsonNode c : b.get("cards")) if (key.equals(c.get("key").asString())) return c;
    throw new AssertionError("没有卡 " + key);
  }

  static String text(JsonNode n) {
    return n == null || n.isNull() ? null : n.asString();
  }

  @Test
  @DisplayName("今日返佣（Q1）和 Top 5 IB（Q3）：待结算 + 已结 + 未配返佣都算、按成交服务器日；较昨日全天（Q2）；昨天 0 → null；"
      + "Top IB 本月、倒序、并列按客户号、上月的不算、占比；销售甲看不到乙名下 IB 的佣金，全部范围看得到两人的合计")
  void 返佣和TopIb() throws Exception {
    clock.set(NOW);
    LocalDate today = ServerTime.serverDay(NOW);
    Staff a = staff(role("OWN", "ZJ-02"), "看板二期甲");
    Staff b = staff(role("OWN", "ZJ-02"), "看板二期乙");
    Staff all = staff(role("ALL", "ZJ-02"), "看板二期全部");
    long ibA = ib(customer(NOW.minusSeconds(86_400 * 100L), a.id()));
    long ibA2 = ib(customer(NOW.minusSeconds(86_400 * 100L), a.id()));
    long ibA3 = ib(customer(NOW.minusSeconds(86_400 * 100L), a.id()));
    long ibB = ib(customer(NOW.minusSeconds(86_400 * 100L), b.id()));
    item(ibA, "10.00", "PENDING", null, today);
    item(ibA, "5.00", "SETTLED", null, today);
    item(ibA, "0.00", "PENDING", "UNCONFIGURED", today);
    item(ibA, "7.50", "SETTLED", null, today.minusDays(1));
    item(ibA2, "3.00", "SETTLED", null, today.withDayOfMonth(2));
    item(ibA3, "3.00", "SETTLED", null, today.withDayOfMonth(3));
    item(ibA3, "500.00", "SETTLED", null, today.withDayOfMonth(1).minusDays(1)); // 上个月最后一天：不进本月 Top
    item(ibB, "100.00", "PENDING", null, today);

    JsonNode da = dash(login(a, IP), null);
    assertThat(da.get("span").asString()).isEqualTo("today");
    assertThat(da.get("rebate").get("today").asString()).as("待结算 10 + 已结 5 + 未配返佣 0").isEqualTo("15.00");
    assertThat(da.get("rebate").get("cur").asString()).isEqualTo("15.00");
    assertThat(da.get("rebate").get("prev").asString()).as("昨天全天").isEqualTo("7.50");
    assertThat(da.get("rebate").get("changePct").asString()).as("(15 − 7.5) ÷ 7.5").isEqualTo("100.0");
    List<String> top = da.get("topIb").valueStream().map(x -> x.get("rank").asInt() + " " + x.get("ibNo").asString() + " " + x.get("amount").asString()).toList();
    String noA = jdbc.queryForObject("SELECT c.customer_no FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?", String.class, ibA);
    String noA2 = jdbc.queryForObject("SELECT c.customer_no FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?", String.class, ibA2);
    String noA3 = jdbc.queryForObject("SELECT c.customer_no FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE n.id = ?", String.class, ibA3);
    String first3 = noA2.compareTo(noA3) < 0 ? noA2 : noA3;
    String second3 = first3.equals(noA2) ? noA3 : noA2;
    assertThat(top).as("本月：甲 22.50 第一；两个 3.00 并列按客户号升序；上月 500 不算；乙名下的 IB 不出现")
        .containsExactly("1 " + noA + " 22.50", "2 " + first3 + " 3.00", "3 " + second3 + " 3.00");
    assertThat(da.get("topIb").get(0).get("sharePct").asString()).as("22.5 ÷ 28.5").isEqualTo("78.9");
    assertThat(da.get("topIb").get(0).get("name").asString()).startsWith("看板二期");
    assertThat(da.toString()).as("不回 ib_node 自增 id").doesNotContain("\"ibId\"").doesNotContain("\"id\"");

    JsonNode db = dash(login(b, IP), "today");
    assertThat(db.get("rebate").get("today").asString()).isEqualTo("100.00");
    assertThat(db.get("rebate").get("changePct").isNull()).as("昨天 0 → null（页面\"—\"）").isTrue();
    assertThat(db.get("topIb")).hasSize(1);

    JsonNode dAll = dash(login(all, IP), null);
    assertThat(new BigDecimal(dAll.get("rebate").get("today").asString())).as("全部范围：至少甲乙两人今天的 115（库里可能还有别的类的）")
        .isGreaterThanOrEqualTo(new BigDecimal("115.00"));
  }

  @Test
  @DisplayName("时间段切换（Q2）：今天比昨天全天、近 7 天比上一个 7 天、本月比上月同期（12-21 以后的不算）；服务器日边界 23:59:59 归昨天、00:00:00 归今天；"
      + "近 30 天趋势 30 个点（最早 12-22）和合计；原有字段不变；坏的 span 400")
  void 时间段和边界() throws Exception {
    clock.set(NOW);
    LocalDate today = ServerTime.serverDay(NOW);
    Staff a = staff(role("OWN", "ZJ-02"), "看板二期段");
    long c = customer(NOW.minusSeconds(86_400 * 100L), a.id());
    Instant todayStart = ServerTime.dayStartUtc(today);
    withdrawDone(c, "30.00", todayStart); // 00:00:00 → 今天
    withdrawDone(c, "20.00", todayStart.minusSeconds(1)); // 昨天 23:59:59 → 昨天
    withdrawDone(c, "40.00", ServerTime.dayStartUtc(LocalDate.of(2027, 1, 10)).plusSeconds(3600));
    withdrawDone(c, "50.00", ServerTime.dayStartUtc(LocalDate.of(2026, 12, 5)).plusSeconds(3600));
    withdrawDone(c, "60.00", ServerTime.dayStartUtc(LocalDate.of(2026, 12, 25)).plusSeconds(3600));
    withdrawDone(c, "70.00", ServerTime.dayStartUtc(LocalDate.of(2026, 12, 21)).minusSeconds(1)); // 12-20 23:59:59 → 上月同期里
    Cookie ca = login(a, IP);

    JsonNode t = dash(ca, "today");
    assertThat(card(t, "withdrawal").get("value").asString()).as("原有字段：今天").isEqualTo("30.00");
    assertThat(card(t, "withdrawal").get("cur").asString()).isEqualTo("30.00");
    assertThat(card(t, "withdrawal").get("prev").asString()).isEqualTo("20.00");
    assertThat(card(t, "withdrawal").get("changePct").asString()).isEqualTo("50.0");
    assertThat(card(t, "netDeposit").get("changePct").asString()).as("−30 比 −20：多出 50%（按绝对值做分母）").isEqualTo("-50.0");
    assertThat(card(t, "registrations").get("changePct").isNull()).as("昨天没有注册 → null").isTrue();
    assertThat(t.get("range").get("from").asString()).isEqualTo("2027-01-20");
    assertThat(t.get("prevRange").get("from").asString()).isEqualTo("2027-01-19");

    JsonNode w = dash(ca, "7d");
    assertThat(card(w, "withdrawal").get("cur").asString()).as("01-14～01-20").isEqualTo("50.00");
    assertThat(card(w, "withdrawal").get("prev").asString()).as("01-07～01-13").isEqualTo("40.00");
    assertThat(card(w, "withdrawal").get("changePct").asString()).isEqualTo("25.0");
    assertThat(card(w, "withdrawal").get("value").asString()).as("原有字段不跟时间段变").isEqualTo("30.00");

    JsonNode m = dash(ca, "month");
    assertThat(card(m, "withdrawal").get("cur").asString()).as("01-01～01-20").isEqualTo("90.00");
    assertThat(card(m, "withdrawal").get("prev").asString()).as("上月同期 12-01～12-20：50 + 70，12-25 的 60 不算").isEqualTo("120.00");
    assertThat(card(m, "withdrawal").get("changePct").asString()).isEqualTo("-25.0");
    assertThat(m.get("prevRange").get("to").asString()).isEqualTo("2026-12-20");

    List<String> days = m.get("trend").valueStream().map(x -> x.get("serverDay").asString()).toList();
    assertThat(days).hasSize(30).startsWith("2026-12-22").endsWith("2027-01-20");
    assertThat(m.get("trendSum").get("withdrawal").asString()).as("12-22～01-20：60 + 40 + 20 + 30").isEqualTo("150.00");
    assertThat(m.get("trendSum").get("netDeposit").asString()).isEqualTo("-150.00");
    assertThat(m.get("days")).as("原有 7 天字段照旧").hasSize(7);

    getAs("/api/admin/home/dashboard?span=year", IP, ca).andExpect(status().isBadRequest());
  }

  @Test
  @DisplayName("夏令时切换日（服务器 GMT+2 → GMT+3，2027-03-14）：这一天只有 23 小时，前一天 23:59:59 归前一天、这天 00:00:00 归这天，按 ServerTime 换算")
  void 夏令时切换日() throws Exception {
    LocalDate day = LocalDate.of(2027, 3, 15);
    Instant start = ServerTime.dayStartUtc(day);
    assertThat(ServerTime.offsetHours(start)).as("3-15 已是夏令").isEqualTo(3);
    assertThat(ServerTime.offsetHours(ServerTime.dayStartUtc(LocalDate.of(2027, 3, 13)))).as("3-13 还是冬令").isEqualTo(2);
    clock.set(start.plusSeconds(5 * 3600));
    Staff a = staff(role("OWN", "ZJ-02"), "看板二期夏令");
    long c = customer(start.minusSeconds(86_400 * 100L), a.id());
    withdrawDone(c, "11.00", start);
    withdrawDone(c, "22.00", start.minusSeconds(1));
    withdrawDone(c, "33.00", ServerTime.dayStartUtc(LocalDate.of(2027, 3, 14)));
    JsonNode t = dash(login(a, IP), "today");
    assertThat(card(t, "withdrawal").get("cur").asString()).isEqualTo("11.00");
    assertThat(card(t, "withdrawal").get("prev").asString()).as("3-14 全天（23 小时）：22 + 33").isEqualTo("55.00");
  }

  @Test
  @DisplayName("待审批分布：按类型数能领的单，合计 = 审批中心角标；只看自己名下客户的审核人看不到别人名下客户的单；没有 ZJ-02 的人看板 403")
  void 待审批分布() throws Exception {
    clock.set(NOW);
    String own = role("OWN", "ZJ-02", "SP-01", "ZJ-08");
    Staff me = staff(own, "看板二期审核");
    Staff other = staff(own, "看板二期别人");
    pendingAdjustments(2, customer(NOW.minusSeconds(86_400L), me.id()));
    pendingAdjustments(3, customer(NOW.minusSeconds(86_400L), other.id()));
    Cookie c = login(me, IP);
    JsonNode d = dash(c, null);
    JsonNode badge = body(getAs("/api/admin/approvals/badge", IP, c).andExpect(status().isOk()));
    assertThat(d.get("approvalTotal").asLong()).as("合计 = 角标").isEqualTo(badge.get("n").asLong()).isEqualTo(2);
    assertThat(d.get("approvalMix")).hasSize(1);
    assertThat(d.get("approvalMix").get(0).get("type").asString()).isEqualTo("ADJUSTMENT");
    assertThat(d.get("approvalMix").get(0).get("zh").asString()).isEqualTo("调账审批");
    assertThat(d.get("approvalMix").get(0).get("n").asLong()).isEqualTo(2);

    Staff noDash = staff(role("OWN", "SP-01", "ZJ-08"), "看板二期无看板");
    Cookie cn = login(noDash, IP); // 登录单独一句：只读 GET 被拒不和写请求同一条语句
    getAs("/api/admin/home/dashboard?span=month", IP, cn).andExpect(status().isForbidden());
  }
}
