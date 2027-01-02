package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.ServerTime;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 界面改版 PR2（《改版需求说明-后端展示项》第 3 节）：门户 IB 首页概览 {@code GET /api/portal/ib/overview}。
 * 本月佣金 / 近 14 天每日佣金只算本人那一层（下级那一层、别的 IB 的不算），所有状态都算；本月入金（Q4）按名下账号所属客户、一个客户只算一次，
 * 这里核出金那一半（入金走只增的业绩事件，类结束清不掉客户，不在这里造；加法同一段代码）；本月手数较上月同期（Q5）；不是 IB 404 NOT_IB；不回自增 id。
 */
class PortalIbOverviewTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  private static final AtomicLong NO = new AtomicLong(720_000_000L + Math.floorMod(System.nanoTime(), 100_000_000L));
  /** 服务器日 2027-01-20：本月 01-01～01-20，近 14 天 01-07～01-20，上月同期 2026-12-01～12-20 */
  static final Instant NOW = Instant.parse("2027-01-20T10:00:00Z");

  @Autowired
  app.crm.mtsync.api.MtSync mt;

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private Cookie login(String email) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
  }

  private long ib(long customer, Long parent) {
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)",
        customer, parent, parent == null ? 1 : 2, "OV" + NO.incrementAndGet(), now().minusDays(90), now().minusDays(90));
    return jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customer);
  }

  private void item(long ibNode, String amount, String status, LocalDate serverDay) {
    LocalDateTime t = LocalDateTime.ofInstant(ServerTime.dayStartUtc(serverDay), ZoneOffset.UTC).plusHours(2);
    jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol_group, symbol, volume_raw, rate_per_lot, amount,"
        + " status, server_day, settle_day, time_utc) VALUES (?, ?, 1, 8100001, 'real\\\\ov', 'Forex', 'EURUSD', 10000, 6.00, ?, ?, ?, ?, ?)",
        NO.incrementAndGet(), ibNode, new BigDecimal(amount), status, serverDay, serverDay.plusDays(1), t);
  }

  private void account(long login, long customer, long ibNode) {
    mt.upsertLocalAccount(login, customer, null, "real\\ov", 100, now().minusDays(30));
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
        login, ibNode, now().minusDays(30));
  }

  private void close(long login, long volume, LocalDate serverDay) {
    LocalDateTime at = serverDay.atTime(10, 0);
    jdbc.update("INSERT INTO deal_copy (deal, login, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset, server_day,"
        + " symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, ?, 'EURUSD', 1, 1, ?, 0, ?, ?, 2, ?, 'Forex', ?, JSON_OBJECT())",
        NO.incrementAndGet(), login, volume, at, at.minusHours(2), serverDay, at);
  }

  private void withdrawDone(long customerId, String amount, Instant at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        "OVW" + NO.incrementAndGet(), customerId, new BigDecimal(amount), Timestamp.from(at), Timestamp.from(at));
  }

  @Test
  @DisplayName("IB 概览主流程：本月佣金 / 近 14 天（补 0、合计）只算本人那一层；本月出金按客户算一次（两个账号不算两遍）、月初 00:00:00 算本月、前 1 秒不算；"
      + "手数本月比上月同期（12-20 以后的不算）；名下账号含经下级的；别的 IB 的不算；不是 IB 404、没登录 401")
  void overview() throws Exception {
    clock.set(NOW);
    LocalDate today = ServerTime.serverDay(NOW);
    String email = uniqueEmail("ov");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(120));
    long myIb = ib(me, null);
    long subIb = ib(seedVerifiedCustomer(uniqueEmail("ov-sub"), PASSWORD, "SG", now().minusDays(120)), myIb);
    long otherIb = ib(seedVerifiedCustomer(uniqueEmail("ov-x"), PASSWORD, "SG", now().minusDays(120)), null);
    long d1 = seedVerifiedCustomer(uniqueEmail("ov-d1"), PASSWORD, "SG", now().minusDays(60));
    long s1 = seedVerifiedCustomer(uniqueEmail("ov-s1"), PASSWORD, "SG", now().minusDays(60));
    long x1 = seedVerifiedCustomer(uniqueEmail("ov-x1"), PASSWORD, "SG", now().minusDays(60));
    long base = 8_700_000L + Math.floorMod(System.nanoTime(), 90_000L) * 10;
    account(base, d1, myIb);
    account(base + 1, d1, myIb);
    account(base + 2, s1, subIb);
    account(base + 3, x1, otherIb);

    item(myIb, "6.00", "PENDING", today);
    item(myIb, "2.50", "SETTLED", today.minusDays(3));
    item(myIb, "1.00", "SETTLED", today.withDayOfMonth(1));
    item(myIb, "9.00", "SETTLED", today.withDayOfMonth(1).minusDays(1));
    item(subIb, "50.00", "PENDING", today);
    item(otherIb, "70.00", "PENDING", today);

    Instant monthStart = ServerTime.dayStartUtc(today.withDayOfMonth(1));
    withdrawDone(d1, "10.00", monthStart);
    withdrawDone(d1, "99.00", monthStart.minusSeconds(1));
    withdrawDone(s1, "5.00", NOW.minusSeconds(60));
    withdrawDone(x1, "77.00", NOW.minusSeconds(60));

    close(base, 10_000, today);
    close(base + 2, 5_000, today.withDayOfMonth(3));
    close(base + 3, 90_000, today);
    close(base, 30_000, LocalDate.of(2026, 12, 10));
    close(base, 100_000, LocalDate.of(2026, 12, 25));

    Cookie s = login(email);
    JsonNode o = body(getAs("/api/portal/ib/overview", s).andExpect(status().isOk()));
    assertThat(o.get("monthCommission").asString()).as("本人那一层：6 + 2.5 + 1；上月 9、下级 50、别人 70 不算").isEqualTo("9.50");
    assertThat(o.get("daily")).hasSize(14);
    assertThat(o.get("daily").get(0).get("serverDay").asString()).isEqualTo("2027-01-07");
    assertThat(o.get("daily").get(13).get("serverDay").asString()).isEqualTo("2027-01-20");
    assertThat(o.get("daily").get(13).get("amount").asString()).isEqualTo("6.00");
    assertThat(o.get("daily").get(10).get("amount").asString()).as("01-17").isEqualTo("2.50");
    assertThat(o.get("daily").get(0).get("amount").asString()).as("没有的天补 0").isEqualTo("0.00");
    assertThat(o.get("sum14").asString()).as("01-01 的 1.00 不在 14 天里").isEqualTo("8.50");
    assertThat(o.get("monthWithdraw").asString()).as("d1 两个账号只算一次 10 + s1 的 5；月初前 1 秒的 99、别的 IB 名下的 77 不算").isEqualTo("15.00");
    assertThat(o.get("monthDeposit").asString()).as("净入金 = 入金 0 − 出金 15").isEqualTo("-15.00");
    assertThat(o.get("depositCustomers").asInt()).isEqualTo(2);
    assertThat(o.get("accountCount").asInt()).as("自己名下 2 个 + 经下级 1 个").isEqualTo(3);
    assertThat(o.get("lots").asString()).isEqualTo("1.50");
    assertThat(o.get("lotsPrev").asString()).as("上月同期 12-01～12-20：3.00；12-25 的不算").isEqualTo("3.00");
    assertThat(o.get("lotsChangePct").asString()).isEqualTo("-50.0");
    assertThat(o.get("prevRange").get("to").asString()).isEqualTo("2026-12-20");
    assertThat(o.toString()).as("不回自增 id（C162）").doesNotContain("\"id\"").doesNotContain("ibId").doesNotContain("customerId");

    String plain = uniqueEmail("ov-plain");
    seedVerifiedCustomer(plain, PASSWORD, "SG", now().minusDays(10));
    Cookie p = login(plain);
    getAs("/api/portal/ib/overview", p).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_IB"));
    getAs("/api/portal/ib/overview").andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("IB 概览空数据：刚成为 IB、名下没有账号也没有佣金：各项 0、14 天都是 0.00、较上月 null（页面\"—\"）")
  void empty() throws Exception {
    clock.set(NOW);
    String email = uniqueEmail("ov-e");
    long me = seedVerifiedCustomer(email, PASSWORD, "SG", now().minusDays(120));
    ib(me, null);
    JsonNode o = body(getAs("/api/portal/ib/overview", login(email)).andExpect(status().isOk()));
    assertThat(o.get("monthCommission").asString()).isEqualTo("0.00");
    assertThat(o.get("sum14").asString()).isEqualTo("0.00");
    assertThat(o.get("daily")).hasSize(14);
    assertThat(o.get("monthDeposit").asString()).isEqualTo("0.00");
    assertThat(o.get("accountCount").asInt()).isZero();
    assertThat(o.get("lots").asString()).isEqualTo("0.00");
    assertThat(o.get("lotsChangePct").isNull()).isTrue();
  }
}
