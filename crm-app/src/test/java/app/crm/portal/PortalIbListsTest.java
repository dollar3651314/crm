package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap-2 H2、H3（原型 外部门户 ibcomm、ibclients）：IB 门户"佣金"明细的统计（成交笔数、计佣手数、我拿合计）、筛选（成交号、状态、产品）、
 * "按哪版规则"；"名下客户"的本月手数、来源 / 用户组筛选。经 HTTP 调门户接口（参数一路接到查询），统计一律拿明细逐行加起来对：统计和明细必须是同一批行。
 * 佣金明细、成交副本直接插（算佣本身由契约 E 管）；类结束删掉本类造的客户（arch/LeftoverRowsGuard）。
 */
class PortalIbListsTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  private static final AtomicLong NO = new AtomicLong(700_000_000L + Math.floorMod(System.nanoTime(), 100_000_000L));

  @Autowired
  app.crm.mtsync.api.MtSync mt;

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private Cookie login(String email) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
  }

  /** 建 IB（顶级），返回 ib_node.id */
  private long ib(long customer) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE', ?, ?)",
        customer, "PG" + NO.incrementAndGet(), now().minusDays(30), now().minusDays(30));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customer);
  }

  private long item(long ibNode, long login, String symbol, long volumeRaw, String amount, String status, String reason, Long planVersion, Long chainVersion,
      LocalDateTime at) {
    long deal = NO.incrementAndGet();
    jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount, plan_version_id,"
        + " chain_version_id, reason, status, server_day, settle_day, time_utc) VALUES (?, ?, 1, ?, 'real\\\\pg', 'Forex\\\\Major', ?, ?, 6.00, ?, ?, ?, ?, ?, ?, ?, ?)",
        deal, ibNode, login, symbol, volumeRaw, new BigDecimal(amount), planVersion, chainVersion, reason, status, at.toLocalDate(), at.toLocalDate(), at);
    return deal;
  }

  /** 明细逐行加：笔数、手数、金额 */
  private static void statsMatchItems(JsonNode page) {
    BigDecimal lots = BigDecimal.ZERO.setScale(2);
    BigDecimal amt = BigDecimal.ZERO.setScale(2);
    int n = 0;
    for (JsonNode it : page.get("items")) {
      lots = lots.add(new BigDecimal(it.get("lots").asString()));
      amt = amt.add(new BigDecimal(it.get("amount").asString()));
      n++;
    }
    assertThat(page.get("total").asLong()).as("total = 明细行数").isEqualTo(n);
    assertThat(page.get("stats").get("deals").asLong()).as("成交笔数 = 明细行数").isEqualTo(n);
    assertThat(page.get("stats").get("lots").asString()).as("计佣手数 = 明细逐行加").isEqualTo(lots.toPlainString());
    assertThat(page.get("stats").get("amount").asString()).as("我拿合计 = 明细逐行加").isEqualTo(amt.toPlainString());
  }

  private static List<String> deals(JsonNode page) {
    List<String> out = new ArrayList<>();
    for (JsonNode it : page.get("items")) out.add(it.get("deal").asString());
    return out;
  }

  @Test
  @DisplayName("H3 门户佣金明细：统计 = 筛完的明细逐行加（翻页也按全部）；按成交号 / 状态 / 产品筛；按哪版规则（方案名 + 版本 + 链路额度版本）；未配返佣单独一类；只看自己那一层；坏筛选 400")
  void commissions() throws Exception {
    String email = uniqueEmail("pg2c");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    long other = seedVerifiedCustomer(uniqueEmail("pg2c-o"), PASSWORD, "SG", now().minusDays(60));
    long myIb = ib(me);
    long otherIb = ib(other);
    String planName = "PG2方案" + NO.incrementAndGet();
    jdbc.update("INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (?, 'ACTIVE', 1, ?, ?)", planName, now(), now());
    long plan = jdbc.queryForObject("SELECT id FROM rebate_plan WHERE name = ?", Long.class, planName);
    jdbc.update("INSERT INTO plan_version (plan_id, version_no, status, content_json, created_by, created_at, updated_at) VALUES (?, 3, 'ACTIVE', JSON_OBJECT(), 1, ?, ?)",
        plan, now(), now());
    long pv = jdbc.queryForObject("SELECT id FROM plan_version WHERE plan_id = ? AND version_no = 3", Long.class, plan);
    jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, created_by, created_at, updated_at)"
        + " VALUES (?, 2, 'ACTIVE', 'QUOTA', ?, JSON_OBJECT(), 1, ?, ?)", myIb, plan, now(), now());
    long cv = jdbc.queryForObject("SELECT id FROM chain_quota_version WHERE bottom_ib_id = ? AND version_no = 2", Long.class, myIb);
    LocalDateTime t = now().minusHours(2);
    long login = 8_100_000L + Math.floorMod(System.nanoTime(), 800_000L);
    long e1 = item(myIb, login, "EURUSD", 10_000, "6.00", "SETTLED", null, pv, cv, t.minusMinutes(5));
    long e2 = item(myIb, login, "EURUSD", 5_000, "3.00", "PENDING", null, pv, cv, t.minusMinutes(4));
    long g1 = item(myIb, login, "GBPUSD", 20_000, "12.50", "PENDING", null, pv, null, t.minusMinutes(3));
    long x1 = item(myIb, login, "XAUUSD", 30_000, "0.00", "PENDING", "UNCONFIGURED", null, null, t.minusMinutes(2));
    item(otherIb, login, "EURUSD", 10_000, "99.00", "PENDING", null, pv, cv, t.minusMinutes(1));
    Cookie s = login(email);

    JsonNode all = body(getAs("/api/portal/ib/commissions?size=50&span=30d", s).andExpect(status().isOk()));
    assertThat(deals(all)).as("新 → 旧；别的 IB 的明细不出现").containsExactly(String.valueOf(x1), String.valueOf(g1), String.valueOf(e2), String.valueOf(e1));
    statsMatchItems(all);
    assertThat(all.get("stats").get("lots").asString()).isEqualTo("6.50");
    assertThat(all.get("stats").get("amount").asString()).isEqualTo("21.50");
    List<String> symbols = new ArrayList<>();
    for (JsonNode x : all.get("stats").get("symbols")) symbols.add(x.asString());
    assertThat(symbols).as("产品下拉 = 这段时间出现过的品种").containsExactly("EURUSD", "GBPUSD", "XAUUSD");
    JsonNode eur = all.get("items").get(3);
    assertThat(eur.get("plan").asString()).isEqualTo(planName);
    assertThat(eur.get("planVersion").asInt()).isEqualTo(3);
    assertThat(eur.get("chainVersion").asInt()).isEqualTo(2);
    assertThat(eur.get("unconfigured").asBoolean()).isFalse();
    JsonNode gbp = all.get("items").get(1);
    assertThat(gbp.get("chainVersion").isNull()).as("没有链路额度版本：空").isTrue();
    JsonNode xau = all.get("items").get(0);
    assertThat(xau.get("unconfigured").asBoolean()).as("未配返佣").isTrue();
    assertThat(xau.get("plan").isNull() && xau.get("planVersion").isNull() && xau.get("chainVersion").isNull()).isTrue();
    assertThat(all.toString()).as("不回自增 id（C162）").doesNotContain("\"id\"").doesNotContain("VersionId").doesNotContain("\"ibId\"");

    JsonNode byDeal = body(getAs("/api/portal/ib/commissions?size=50&deal=" + g1, s).andExpect(status().isOk()));
    assertThat(deals(byDeal)).containsExactly(String.valueOf(g1));
    statsMatchItems(byDeal);
    getAs("/api/portal/ib/commissions?size=50&deal=" + String.valueOf(g1).substring(1), s).andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.stats.amount").value("0.00"));

    JsonNode byEur = body(getAs("/api/portal/ib/commissions?size=50&symbol=EURUSD", s).andExpect(status().isOk()));
    assertThat(deals(byEur)).containsExactly(String.valueOf(e2), String.valueOf(e1));
    statsMatchItems(byEur);
    assertThat(byEur.get("stats").get("symbols").size()).as("产品下拉不受筛选影响").isEqualTo(3);

    JsonNode pending = body(getAs("/api/portal/ib/commissions?size=50&status=PENDING", s).andExpect(status().isOk()));
    JsonNode settled = body(getAs("/api/portal/ib/commissions?size=50&status=SETTLED", s).andExpect(status().isOk()));
    JsonNode unconf = body(getAs("/api/portal/ib/commissions?size=50&status=UNCONFIGURED", s).andExpect(status().isOk()));
    assertThat(deals(pending)).as("待结算不含未配返佣").containsExactly(String.valueOf(g1), String.valueOf(e2));
    assertThat(deals(settled)).containsExactly(String.valueOf(e1));
    assertThat(deals(unconf)).containsExactly(String.valueOf(x1));
    statsMatchItems(pending);
    statsMatchItems(settled);
    statsMatchItems(unconf);
    assertThat(pending.get("total").asLong() + settled.get("total").asLong() + unconf.get("total").asLong()).as("三类互斥、加起来 = 全部")
        .isEqualTo(all.get("total").asLong());
    JsonNode combo = body(getAs("/api/portal/ib/commissions?size=50&status=PENDING&symbol=EURUSD", s).andExpect(status().isOk()));
    assertThat(deals(combo)).containsExactly(String.valueOf(e2));
    statsMatchItems(combo);

    // 翻页：统计按筛完的全部行，不是只算这一页
    for (int k = 0; k < 8; k++) item(myIb, login, "EURUSD", 1_000, "0.60", "PENDING", null, pv, cv, t.minusMinutes(30 + k));
    JsonNode p1 = body(getAs("/api/portal/ib/commissions?size=10", s).andExpect(status().isOk()));
    assertThat(p1.get("items").size()).isEqualTo(10);
    assertThat(p1.get("stats").get("deals").asLong()).isEqualTo(12);
    assertThat(p1.get("stats").get("lots").asString()).isEqualTo("7.30");
    assertThat(p1.get("stats").get("amount").asString()).isEqualTo("26.30");
    JsonNode p2 = body(getAs("/api/portal/ib/commissions?size=10&after=" + p1.get("next").asString(), s).andExpect(status().isOk()));
    assertThat(p2.get("items").size()).isEqualTo(2);
    assertThat(p2.get("stats").get("deals").asLong()).as("第二页的统计同样是全部").isEqualTo(12);
    List<String> joined = new ArrayList<>(deals(p1));
    joined.addAll(deals(p2));
    assertThat(joined).as("两页接起来不重不漏").doesNotHaveDuplicates().hasSize(12);

    // 坏筛选：400 BAD_FILTER；空白 = 不筛
    for (String bad : List.of("deal=12a", "deal=１２", "deal=12345678901234567890", "status=DONE", "status=pending")) {
      getAs("/api/portal/ib/commissions?size=10&" + bad, s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));
    }
    getAs("/api/portal/ib/commissions?size=10&deal= &status=&symbol=", s).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(12));
    // 不是 IB：404；没登录 401
    String plainEmail = uniqueEmail("pg2c-p");
    seedVerifiedCustomer(plainEmail, PASSWORD, "SG", now().minusDays(60));
    Cookie plain = login(plainEmail);
    getAs("/api/portal/ib/commissions?status=PENDING", plain).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_IB"));
    getAs("/api/portal/ib/commissions?status=PENDING").andExpect(status().isUnauthorized());
  }

  private void dealCopy(long login, int action, int entry, long volume, long volumeClosed, LocalDate serverDay) {
    LocalDateTime at = serverDay.atTime(10, 0);
    jdbc.update("INSERT INTO deal_copy (deal, login, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day,"
        + " symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, 'EURUSD', ?, ?, ?, ?, ?, ?, 2, ?, 'Forex\\\\Major', ?, JSON_OBJECT())",
        NO.incrementAndGet(), login, action, entry, volume, volumeClosed, at, at.minusHours(2), serverDay, at);
  }

  private void account(long login, long customer, long ibNode, String group) {
    mt.upsertLocalAccount(login, customer, null, group, 100, now().minusDays(3));
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
        login, ibNode, now().minusDays(3));
  }

  @Test
  @DisplayName("H2 名下客户：每个账号本月手数（平仓类、INOUT 取平仓量；开仓、余额类、上个月的不算）；统计本月手数合计 = 行逐个加；按来源、用户组筛，统计跟着筛；坏来源 400")
  void clients() throws Exception {
    String email = uniqueEmail("pg2k");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(60));
    long myIb = ib(me);
    String group = "real\\pg2-" + NO.incrementAndGet();
    String typeCode = "PG2" + Math.floorMod(NO.incrementAndGet(), 1_000_000);
    jdbc.update("INSERT INTO mt_account_type (code, name_zh, name_en, mt_group, leverage_tiers, visible, sort, created_at) VALUES (?, '测试用户组', 'Test group', ?, '100', 0, 999, ?)",
        typeCode, group, now());
    try {
      long directCust = seedVerifiedCustomer(uniqueEmail("pg2k-d"), PASSWORD, "SG", now().minusDays(20));
      jdbc.update("UPDATE customer SET parent_ib_id = ? WHERE id = ?", me, directCust);
      long movedCust = seedVerifiedCustomer(uniqueEmail("pg2k-m"), PASSWORD, "SG", now().minusDays(20));
      long base = 8_900_000L + Math.floorMod(System.nanoTime(), 90_000L) * 10;
      long direct = base;
      long moved = base + 1;
      account(direct, directCust, myIb, group);
      account(moved, movedCust, myIb, "real\\pg2-none");
      LocalDate today = app.crm.common.time.ServerTime.serverDay(clock.instant());
      LocalDate first = today.withDayOfMonth(1);
      dealCopy(direct, 1, 1, 10_000, 0, today); // 平仓 1.00
      dealCopy(direct, 0, 2, 40_000, 15_000, first); // INOUT：取平仓量 1.50
      dealCopy(direct, 0, 3, 2_500, 0, today); // OUT_BY 0.25
      dealCopy(direct, 0, 0, 70_000, 0, today); // 开仓：不算
      dealCopy(direct, 2, 0, 990_000, 0, today); // 余额类：不算
      dealCopy(direct, 6, 1, 330_000, 0, today); // 余额类（这里是信用）就算 entry 不是 IN 也不算：只认买卖（action 0 / 1），和算佣同一口径
      dealCopy(direct, 1, 1, 80_000, 0, first.minusDays(1)); // 上个月：不算
      dealCopy(moved, 1, 1, 5_000, 0, today); // 0.50
      Cookie s = login(email);

      JsonNode all = body(getAs("/api/portal/ib/customers", s).andExpect(status().isOk()));
      Map<Long, JsonNode> byLogin = new java.util.HashMap<>();
      for (JsonNode r : all.get("items")) if (!r.get("account").isNull()) byLogin.put(r.get("account").asLong(), r);
      assertThat(byLogin.get(direct).get("lots").asString()).as("1.00 + 1.50 + 0.25").isEqualTo("2.75");
      assertThat(byLogin.get(direct).get("source").asString()).isEqualTo("DIRECT");
      assertThat(byLogin.get(direct).get("typeCode").asString()).isEqualTo(typeCode);
      assertThat(byLogin.get(moved).get("lots").asString()).isEqualTo("0.50");
      assertThat(byLogin.get(moved).get("source").asString()).isEqualTo("MOVED");
      assertThat(all.get("stats").get("lots").asString()).as("本月手数合计 = 行逐个加").isEqualTo(lotSum(all));
      assertThat(all.get("stats").get("lots").asString()).isEqualTo("3.25");
      assertThat(all.get("types").size()).as("用户组下拉：出现过的账号类型").isEqualTo(1);
      assertThat(all.get("types").get(0).get("code").asString()).isEqualTo(typeCode);

      JsonNode onlyDirect = body(getAs("/api/portal/ib/customers?source=DIRECT", s).andExpect(status().isOk()));
      for (JsonNode r : onlyDirect.get("items")) assertThat(r.get("source").asString()).isEqualTo("DIRECT");
      assertThat(onlyDirect.toString()).doesNotContain("\"account\":" + moved);
      assertThat(onlyDirect.get("stats").get("lots").asString()).isEqualTo(lotSum(onlyDirect)).isEqualTo("2.75");
      assertThat(onlyDirect.get("stats").get("viaSub").asLong()).isZero();
      assertThat(onlyDirect.get("stats").get("direct").asLong()).isEqualTo(onlyDirect.get("items").size());
      assertThat(onlyDirect.get("types").size()).as("用户组下拉不受来源筛选影响").isEqualTo(1);

      JsonNode byType = body(getAs("/api/portal/ib/customers?type=" + typeCode, s).andExpect(status().isOk()));
      assertThat(byType.get("items").size()).isEqualTo(1);
      assertThat(byType.get("items").get(0).get("account").asLong()).isEqualTo(direct);
      assertThat(byType.get("stats").get("lots").asString()).isEqualTo("2.75");
      assertThat(byType.get("stats").get("accounts").asLong()).isEqualTo(1);
      getAs("/api/portal/ib/customers?source=SUB", s).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0))
          .andExpect(jsonPath("$.stats.lots").value("0.00"));
      getAs("/api/portal/ib/customers?source=direct", s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_FILTER"));
      getAs("/api/portal/ib/customers?type=NOPE", s).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
    } finally {
      jdbc.update("DELETE FROM mt_account_type WHERE code = ?", typeCode);
    }
  }

  private static String lotSum(JsonNode page) {
    BigDecimal s = BigDecimal.ZERO.setScale(2);
    for (JsonNode r : page.get("items")) if (!r.get("lots").isNull()) s = s.add(new BigDecimal(r.get("lots").asString()));
    return s.toPlainString();
  }
}
