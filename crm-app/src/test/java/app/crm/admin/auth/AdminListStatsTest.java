package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap-2 后台几张列表的统计卡（原型 commission / ibapps / risk），统计 = 下面明细逐行数 / 加：
 * <ul>
 *   <li>H10 佣金与日结：成交笔数、手数合计（一笔成交只算一次，不按 IB 层数重复）、佣金合计、未配返佣（成交笔数）；"未配返佣"标签只列 reason = UNCONFIGURED 的明细；</li>
 *   <li>H11 IB 申请：申请、待审、已通过、已驳回、已撤回；</li>
 *   <li>H13 风控限制：生效中、限制出金、冻结佣金、禁开新账号（数的都是生效中的）。</li>
 * </ul>
 * 每个列表筛到只剩自己造的行（成交按交易账号；申请、限制按一个没人用的服务器日），一页装得下，统计和行逐个对；类结束按 {@code TestRows} 删干净。
 */
class AdminListStatsTest extends AdminTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.62";
  /** 申请、限制都放在这一天（服务器日；时钟 T0 = 2026-12-09，12 个月以内），别的类不用这一天 */
  private static final String DAY = "2026-02-17";
  static app.crm.arch.LeftoverRowsGuard.Marks marks;
  /** 自己插的申请单号、佣金明细的成交号：这两张表对客户 / IB 没有外键，删客户不会跟着删，要自己删（第一次本机跑就留了 7 张孤儿申请，下一轮统计多数 7 张） */
  static final List<String> APP_NOS = new java.util.concurrent.CopyOnWriteArrayList<>();
  static final List<Long> DEALS = new java.util.concurrent.CopyOnWriteArrayList<>();

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterEach
  void deleteOwnRows() {
    for (String no : APP_NOS) jdbc.update("DELETE FROM ib_application WHERE order_no = ?", no);
    for (Long d : DEALS) jdbc.update("DELETE FROM commission_item WHERE deal = ?", d);
    APP_NOS.clear();
    DEALS.clear();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  long customer(String tag) {
    String no = "LS" + SEQ.incrementAndGet();
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'TH', 'ACTIVE', 'NATURAL', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, email, email, tag + no);
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  long ibNode(long customerId) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, NULL, 'ACTIVE', ?, ?)",
        customerId, LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 0));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
  }

  void item(long deal, long ib, int layer, long login, String symbol, long volume, String amount, String reason, LocalDateTime at) {
    DEALS.add(deal);
    jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, reason, status,"
        + " server_day, settle_day, time_utc) VALUES (?, ?, ?, ?, 'real\\\\ls', 'Forex\\\\Major', ?, ?, 6.00, ?, ?, 'PENDING', ?, ?, ?)",
        deal, ib, layer, login, symbol, volume, new BigDecimal(amount), reason, at.toLocalDate(), at.toLocalDate(), at);
  }

  JsonNode get(Cookie who, String url) throws Exception {
    return body(getAs(url, IP, who).andExpect(status().isOk()));
  }

  @Test
  @DisplayName("crm-proto-gap-2 H10 佣金与日结：成交笔数 / 手数合计（一笔成交只算一次）/ 佣金合计 / 未配返佣 = 明细逐行算；未配返佣标签只列未配返佣的明细；翻页统计不变")
  void commission() throws Exception {
    Cookie sa = login(staff("sa", "统计超管甲"), IP);
    long ibA = ibNode(customer("IB甲"));
    long ibB = ibNode(customer("IB乙"));
    long login = 7_300_000_000L + SEQ.incrementAndGet() % 100_000_000L;
    long deal = 9_100_000_000L + SEQ.incrementAndGet() % 100_000_000L;
    LocalDateTime at = LocalDateTime.ofInstant(T0, ZoneOffset.UTC).minusHours(3);
    // 成交 1：分给两层 IB，各 1.00 手 → 手数合计只算 1.00
    item(deal + 1, ibA, 1, login, "EURUSD", 10_000, "6.00", null, at);
    item(deal + 1, ibB, 2, login, "EURUSD", 10_000, "3.00", null, at);
    // 成交 2：0.50 手
    item(deal + 2, ibA, 1, login, "EURUSD", 5_000, "3.00", null, at.minusMinutes(1));
    // 成交 3、4：未配返佣，记 0（3.00 手、0.25 手）
    item(deal + 3, ibA, 1, login, "XAUUSD", 30_000, "0.00", "UNCONFIGURED", at.minusMinutes(2));
    item(deal + 4, ibB, 1, login, "XAUUSD", 2_500, "0.00", "UNCONFIGURED", at.minusMinutes(3));

    JsonNode all = get(sa, "/api/admin/commission/items?span=30d&size=50&login=" + login);
    JsonNode items = all.get("items");
    assertThat(items.size()).isEqualTo(5);
    Set<Long> deals = new HashSet<>();
    Set<Long> unconfigured = new HashSet<>();
    BigDecimal amount = BigDecimal.ZERO;
    java.util.Map<Long, BigDecimal> lotsByDeal = new java.util.HashMap<>();
    for (JsonNode r : items) {
      long d = r.get("deal").asLong();
      deals.add(d);
      if (!r.get("reason").isNull() && "UNCONFIGURED".equals(r.get("reason").asString())) unconfigured.add(d);
      amount = amount.add(new BigDecimal(r.get("amount").asString()));
      lotsByDeal.put(d, new BigDecimal(r.get("lots").asString()));
    }
    BigDecimal lots = lotsByDeal.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    JsonNode s = all.get("stats");
    assertThat(s.get("items").asLong()).as("明细条数 = 行数").isEqualTo(items.size());
    assertThat(s.get("deals").asLong()).as("成交笔数 = 不同的成交号").isEqualTo(deals.size()).isEqualTo(4);
    assertThat(new BigDecimal(s.get("lots").asString())).as("手数合计 = 每笔成交一次").isEqualByComparingTo(lots).isEqualByComparingTo("4.75");
    assertThat(s.get("lots").asString()).isEqualTo("4.75");
    assertThat(new BigDecimal(s.get("amount").asString())).as("佣金合计 = 明细逐行加").isEqualByComparingTo(amount).isEqualByComparingTo("12.00");
    assertThat(s.get("unconfigured").asLong()).as("未配返佣 = 未配返佣的成交笔数").isEqualTo(unconfigured.size()).isEqualTo(2);

    // 未配返佣标签：只列未配返佣的明细，统计跟着变
    JsonNode nr = get(sa, "/api/admin/commission/items?span=30d&size=50&unconfigured=true&login=" + login);
    assertThat(nr.get("items").size()).isEqualTo(2);
    for (JsonNode r : nr.get("items")) assertThat(r.get("reason").asString()).isEqualTo("UNCONFIGURED");
    assertThat(nr.get("stats").get("deals").asLong()).isEqualTo(2);
    assertThat(nr.get("stats").get("lots").asString()).isEqualTo("3.25");
    assertThat(nr.get("stats").get("amount").asString()).isEqualTo("0.00");
    assertThat(nr.get("stats").get("unconfigured").asLong()).isEqualTo(2);
    assertThat(nr.get("total").asLong()).isEqualTo(2);
    // unconfigured=false 和不带一样
    assertThat(get(sa, "/api/admin/commission/items?span=30d&size=50&unconfigured=false&login=" + login).get("total").asLong()).isEqualTo(5);

    // 翻页：第一页 10 条装不下时（这里只有 5 条，用 size=10 + 成交号筛到 1 笔，两条明细）统计仍按全部
    JsonNode one = get(sa, "/api/admin/commission/items?span=30d&size=10&deal=" + (deal + 1));
    assertThat(one.get("stats").get("deals").asLong()).isEqualTo(1);
    assertThat(one.get("stats").get("lots").asString()).as("两层明细的同一笔成交，手数只算一次").isEqualTo("1.00");
  }

  @Test
  @DisplayName("crm-proto-gap-2 H11 IB 申请：统计卡 申请 / 待审 / 已通过 / 已驳回 / 已撤回 = 列表逐行数；按状态筛后统计跟着变")
  void ibApplications() throws Exception {
    Staff sa = staff("sa", "统计超管乙");
    Cookie c = login(sa, IP);
    LocalDateTime at = LocalDateTime.of(2026, 2, 17, 9, 0); // 服务器 11:00
    String tag = "LS" + SEQ.incrementAndGet();
    List<String> statuses = List.of("PENDING", "PENDING", "APPROVED", "REJECTED", "REJECTED", "REJECTED", "WITHDRAWN");
    for (int k = 0; k < statuses.size(); k++) {
      APP_NOS.add(tag + k);
      jdbc.update("INSERT INTO ib_application (order_no, status, customer_id, source, initiator_staff_id, plan_id, draft_json, created_at, updated_at)"
          + " VALUES (?, ?, ?, 'ADMIN', ?, 1, '{}', ?, ?)", tag + k, statuses.get(k), customer("申请人"), sa.id(), at.plusMinutes(k), at.plusMinutes(k));
    }
    String url = "/api/admin/ib/applications?size=50&from=" + DAY + "&to=" + DAY;
    JsonNode all = get(c, url);
    countsMatch(all, "全部");
    assertThat(all.get("items").size()).as("这一天至少有自己的 7 张").isGreaterThanOrEqualTo(7);
    // 按状态筛：只剩已驳回，统计只有已驳回这一项有数
    JsonNode rejected = get(c, url + "&status=REJECTED");
    countsMatch(rejected, "已驳回");
    assertThat(rejected.get("stats").get("pending").asLong()).isZero();
    assertThat(rejected.get("stats").get("rejected").asLong()).isEqualTo(rejected.get("items").size()).isGreaterThanOrEqualTo(3);
  }

  /** IB 申请：统计 = 行逐个数（一页装得下） */
  static void countsMatch(JsonNode page, String label) {
    assertThat(page.get("next").isNull()).as(label + "：一页装得下").isTrue();
    JsonNode s = page.get("stats");
    assertThat(s.get("total").asLong()).as(label + "：申请 = 行数").isEqualTo(page.get("items").size()).isEqualTo(page.get("total").asLong());
    for (String[] kv : new String[][] {{"pending", "PENDING"}, {"approved", "APPROVED"}, {"rejected", "REJECTED"}, {"withdrawn", "WITHDRAWN"}}) {
      long n = 0;
      for (JsonNode r : page.get("items")) if (kv[1].equals(r.get("status").asString())) n++;
      assertThat(s.get(kv[0]).asLong()).as(label + "：" + kv[0] + " = 这个状态的行数").isEqualTo(n);
    }
  }

  @Test
  @DisplayName("crm-proto-gap-2 H13 风控限制：统计卡（staging 的 stats.cards）生效中 / 限制出金 / 冻结佣金 / 禁开新账号 = 库里生效中的逐行数；解除的不算；不跟状态筛选走")
  void restrictions() throws Exception {
    Cookie c = login(staff("sa", "统计超管丙"), IP);
    LocalDateTime at = LocalDateTime.of(2026, 2, 17, 9, 0);
    Object[][] rows = {{"WITHDRAWAL", "ACTIVE"}, {"WITHDRAWAL", "ACTIVE"}, {"WITHDRAWAL", "RELEASED"}, {"COMMISSION_FREEZE", "ACTIVE"},
        {"COMMISSION_FREEZE", "RELEASED"}, {"OPEN_ACCOUNT_BAN", "ACTIVE"}};
    for (int k = 0; k < rows.length; k++) {
      jdbc.update("INSERT INTO restriction (customer_id, type, status, reason, added_by_type, added_by_name, added_at_utc, created_at, updated_at)"
          + " VALUES (?, ?, ?, '统计用', 'STAFF', '统计', ?, ?, ?)", customer("限制"), rows[k][0], rows[k][1], at.plusMinutes(k), at, at);
    }
    // 统计卡用 staging #273 的口径（风控统计卡 stats.cards，crm-regression-fix-a#2）：现在生效中的条数，按数据范围算、不跟筛选走；
    // 本 PR 原来按筛选算的一套（stats.active / withdrawal …）合 staging 时撤掉了，这里核对 cards = 库里生效中的明细逐条数
    String url = "/api/admin/risk/restrictions?size=50&from=" + DAY + "&to=" + DAY;
    JsonNode all = get(c, url);
    cardsMatch(all, "全部");
    assertThat(all.get("stats").get("cards").get("WITHDRAWAL").asLong()).isGreaterThanOrEqualTo(2);
    JsonNode released = get(c, url + "&status=RELEASED");
    cardsMatch(released, "已解除");
    assertThat(released.get("stats").get("cards")).as("统计卡不跟状态筛选走").isEqualTo(all.get("stats").get("cards"));
  }

  /** 超管看全部：cards = 库里 status=ACTIVE 的限制逐条按种类数 */
  void cardsMatch(JsonNode page, String label) {
    JsonNode cards = page.get("stats").get("cards");
    java.util.Map<String, Long> byType = new java.util.HashMap<>();
    jdbc.query("SELECT type, COUNT(*) FROM restriction WHERE status = 'ACTIVE' GROUP BY type", rs -> {
      byType.put(rs.getString(1), rs.getLong(2));
    });
    long active = byType.values().stream().mapToLong(Long::longValue).sum();
    assertThat(cards.get("active").asLong()).as(label + "：生效中 = 生效中的行").isEqualTo(active);
    assertThat(cards.get("WITHDRAWAL").asLong()).as(label + "：限制出金").isEqualTo(byType.getOrDefault("WITHDRAWAL", 0L));
    assertThat(cards.get("COMMISSION_FREEZE").asLong()).as(label + "：冻结佣金").isEqualTo(byType.getOrDefault("COMMISSION_FREEZE", 0L));
    assertThat(cards.get("OPEN_ACCOUNT_BAN").asLong()).as(label + "：禁开新账号").isEqualTo(byType.getOrDefault("OPEN_ACCOUNT_BAN", 0L));
  }

}
