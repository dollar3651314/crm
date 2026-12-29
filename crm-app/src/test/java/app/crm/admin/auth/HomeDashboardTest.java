package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.time.ServerTime;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap#1 第 3 项：后台首页经营看板接上日报（原型 homeDash）。主流程：有 ZJ-02 的员工打开首页 → 4 张卡是今天的数、下面近 7 天合计 →
 * 近 7 天每天的入金 / 出金（最早在前）；和"日报"页同一口径、同一数据范围（只看自己名下客户的看不到别人的）。
 * 入金走只增的业绩事件（删不掉），这里只造注册、认证、出金；入金和净入金的加总在 {@code HomeTodoServiceTest} 用替身核。
 */
class HomeDashboardTest extends AdminTestSupport {
  private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 1_000_000_000L);
  private static final String IP = "203.0.113.19";
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  Staff ownReporter(String name) {
    String role = "看板-" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?, ?, 'OWN', 0, 'ACTIVE', UTC_TIMESTAMP(3))", role, role);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'ZJ-02')", roleId(role));
    return staff(role, name);
  }

  long customer(Instant createdAt, Instant kycAt, long salesId) {
    String n = "DSH" + SEQ.incrementAndGet();
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source,"
        + " email_verified_at, kyc_verified_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        n, n.toLowerCase() + "@example.test", n.toLowerCase() + "@example.test", "看板客户", "x", "SG", "ACTIVE", salesId, "自然流量",
        Timestamp.from(createdAt), kycAt == null ? null : Timestamp.from(kycAt), Timestamp.from(createdAt), Timestamp.from(createdAt));
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, n);
  }

  void withdrawDone(long customerId, String amount, Instant at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        "DSW" + SEQ.incrementAndGet(), customerId, new BigDecimal(amount), Timestamp.from(at), Timestamp.from(at));
  }

  /** 同一个员工只登录一次（2FA 码同一档不能用第二次） */
  JsonNode dashboard(Cookie c) throws Exception {
    return body(getAs("/api/admin/home/dashboard", IP, c).andExpect(status().isOk()));
  }

  static JsonNode card(JsonNode b, String key) {
    for (JsonNode c : b.get("cards")) if (key.equals(c.get("key").asString())) return c;
    throw new AssertionError("没有卡 " + key);
  }

  @Test
  @DisplayName("看板主流程：4 张卡是今天的数，近 7 天合计（注册卡带近 7 天认证数），近 7 天每天的入金 / 出金最早在前、今天在最后；8 天前的不算；"
      + "和日报接口同一天的数一样；只看自己名下的员工看不到别人名下的")
  void 主流程和数据范围() throws Exception {
    Staff a = ownReporter("看板甲");
    Staff b = ownReporter("看板乙");
    Instant now = clock.instant();
    LocalDate today = ServerTime.serverDay(now);
    Instant todayStart = ServerTime.dayStartUtc(today);
    long c1 = customer(todayStart.plusSeconds(60), todayStart.plusSeconds(120), a.id());
    customer(todayStart.plusSeconds(90), null, a.id());
    long c3 = customer(todayStart.minus(Duration.ofDays(3)), null, a.id());
    customer(todayStart.minus(Duration.ofDays(8)), null, a.id());
    withdrawDone(c1, "30.00", todayStart.plusSeconds(300));
    withdrawDone(c3, "20.00", todayStart.minus(Duration.ofDays(2)).plusSeconds(60));
    withdrawDone(c3, "1000.00", todayStart.minus(Duration.ofDays(9)));
    long other = customer(todayStart.plusSeconds(30), null, b.id());
    withdrawDone(other, "99.00", todayStart.plusSeconds(400));

    Cookie ca = login(a, IP);
    JsonNode d = dashboard(ca);
    assertThat(d.get("ready").asBoolean()).isTrue();
    assertThat(d.get("snapshotAt").asString()).matches("\\d{2}:\\d{2}:\\d{2}");
    assertThat(d.get("cards").valueStream().map(c -> c.get("key").asString()).toList()).containsExactly("deposit", "withdrawal", "netDeposit", "registrations");
    assertThat(card(d, "registrations").get("value").asString()).isEqualTo("2");
    assertThat(card(d, "registrations").get("sum7").asString()).isEqualTo("3");
    assertThat(card(d, "registrations").get("kyc7").asString()).isEqualTo("1");
    assertThat(card(d, "withdrawal").get("value").asString()).isEqualTo("30.00");
    assertThat(card(d, "withdrawal").get("sum7").asString()).isEqualTo("50.00");
    assertThat(card(d, "deposit").get("value").asString()).isEqualTo("0.00");
    assertThat(card(d, "netDeposit").get("value").asString()).isEqualTo("-30.00");
    assertThat(card(d, "netDeposit").get("sum7").asString()).isEqualTo("-50.00");
    List<String> days = d.get("days").valueStream().map(x -> x.get("serverDay").asString()).toList();
    assertThat(days).hasSize(7).startsWith(today.minusDays(6).toString()).endsWith(today.toString());
    assertThat(d.get("days").get(6).get("withdrawal").asString()).isEqualTo("30.00");
    assertThat(d.get("days").get(4).get("withdrawal").asString()).isEqualTo("20.00");
    assertThat(d.get("days").get(4).get("netDeposit").asString()).isEqualTo("-20.00");

    // 和日报页同一口径：今天这一行的数一样
    JsonNode rep = body(getAs("/api/admin/reports/daily?from=" + today + "&to=" + today + "&size=10", IP, ca).andExpect(status().isOk()));
    assertThat(rep.get("items").get(0).get("withdrawTotal").asString()).isEqualTo(card(d, "withdrawal").get("value").asString());
    assertThat(rep.get("items").get(0).get("registrations").asLong()).isEqualTo(2);

    JsonNode e = dashboard(login(b, IP));
    assertThat(card(e, "registrations").get("value").asString()).isEqualTo("1");
    assertThat(card(e, "withdrawal").get("value").asString()).isEqualTo("99.00");
    assertThat(card(e, "withdrawal").get("sum7").asString()).isEqualTo("99.00");
  }

  @Test
  @DisplayName("看板的意外：名下一个客户都没有也是 7 天、各项 0（不是 null、不报错）；没有 ZJ-02 是 403")
  void 没数据和没权限() throws Exception {
    Staff empty = ownReporter("看板空");
    JsonNode d = dashboard(login(empty, IP));
    assertThat(d.get("days")).hasSize(7);
    for (JsonNode x : d.get("days")) assertThat(x.get("deposit").asString()).isEqualTo("0.00");
    assertThat(card(d, "registrations").get("value").asString()).isEqualTo("0");
    assertThat(card(d, "deposit").get("sum7").asString()).isEqualTo("0.00");
    Staff cs = staff("cs", "看板客服");
    Cookie cc = login(cs, IP); // 登录单独一句：看板是只读 GET，和登录（写）不在同一条语句里
    getAs("/api/admin/home/dashboard", IP, cc).andExpect(status().isForbidden());
  }
}
