package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

/**
 * 第 0 批补齐的模拟能力（技术方案 12.3 六类、12.4 造异常）。批量接口是"推断实现"：这里只测模拟器自己说到做到，
 * 不代表真实 MT5 是这样（依赖它们的 crm 用例在对照表里单列）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CapabilityTest {
  @LocalServerPort
  int port;
  SimClient c;

  @BeforeEach
  void setUp() throws Exception {
    c = new SimClient(port);
    c.sim("/sim/reset");
  }

  long add(String group, Object... extra) throws Exception {
    List<Object> kv = new ArrayList<>(List.of("group", group, "leverage", 100, "pass_main", "Main1234", "pass_investor", "Inv12345"));
    kv.addAll(List.of(extra));
    return c.api("/api/user/add", kv.toArray()).path("answer").path("Login").asLong();
  }

  // ---- 1 新命令（推断实现） ----

  @Test
  void 批量接口都带推断实现标记_普通接口只带模拟器标记() throws Exception {
    long l = add("real\\standard");
    for (String p : List.of("/api/group/total", "/api/group/next?index=0", "/api/symbol/total", "/api/symbol/next?index=0",
        "/api/symbol/get_group?symbol=EURUSD&group=real%5Cstandard", "/api/user/logins?group=real*", "/api/user/get_batch?login=" + l,
        "/api/user/account/get_batch?login=" + l, "/api/deal/get_batch?group=*&from=0&to=9999999999")) {
      var r = c.raw(p);
      assertThat(r.headers().firstValue(MarkerFilter.INFERRED_HEADER)).as(p).hasValue("1");
      assertThat(r.headers().firstValue(MarkerFilter.SIM_HEADER)).as(p).hasValue("1");
      assertThat(r.body()).as(p).contains("0 Done");
    }
    var plain = c.raw("/api/user/get?login=" + l);
    assertThat(plain.headers().firstValue(MarkerFilter.SIM_HEADER)).hasValue("1");
    assertThat(plain.headers().firstValue(MarkerFilter.INFERRED_HEADER)).isEmpty();
  }

  @Test
  void 组和品种按序号取全_登录号按掩码_批量取账号和余额() throws Exception {
    long a = add("real\\standard");
    long b = add("real\\ecn");
    long d = add("demo\\standard");
    int groups = c.api("/api/group/total").path("answer").path("total").asInt();
    Set<String> names = new HashSet<>();
    for (int i = 0; i < groups; i++) names.add(c.api("/api/group/next", "index", i).path("answer").path("Group").asString());
    assertThat(names).containsExactlyInAnyOrder("demo\\standard", "real\\standard", "real\\ecn");
    assertThat(c.api("/api/group/next", "index", groups).path("retcode").asString()).isEqualTo(Mt5Error.NOT_FOUND);
    int symbols = c.api("/api/symbol/total").path("answer").path("total").asInt();
    assertThat(symbols).isEqualTo(3);
    assertThat(c.api("/api/symbol/next", "index", 2).path("answer").path("Path").asString()).isEqualTo("Metals\\XAUUSD");

    assertThat(longs(c.api("/api/user/logins", "group", "real*").path("answer"))).containsExactly(a, b);
    assertThat(longs(c.api("/api/user/logins", "group", "*,!real\\ecn").path("answer"))).containsExactly(a, d);
    var batch = c.api("/api/user/get_batch", "login", a + "," + b + ",999999").path("answer");
    assertThat(batch.size()).isEqualTo(2);
    c.api("/api/trade/balance", "login", a, "type", 2, "balance", 100, "comment", "CRM#DEP-261209-000001");
    var acc = c.api("/api/user/account/get_batch", "login", a + "," + b).path("answer");
    assertThat(acc.get(0).path("Balance").asDouble()).isEqualTo(100.0);
    StringBuilder many = new StringBuilder();
    for (int i = 0; i < Mt5Sim.BATCH_MAX + 1; i++) many.append(i == 0 ? "" : ",").append(100000 + i);
    assertThat(c.api("/api/user/get_batch", "login", many).path("retcode").asString()).isEqualTo(Mt5Error.PARAMS);
  }

  // ---- 2 品种和组 ----

  @Test
  void 增删品种_改合约大小_组覆盖点差和代理佣金() throws Exception {
    c.sim("/sim/symbols", "symbol", "XAGUSD", "contractSize", 5000, "digits", 3, "path", "Metals\\XAGUSD");
    c.sim("/sim/symbols", "symbol", "EURUSD", "contractSize", 10000);
    assertThat(c.api("/api/symbol/total").path("answer").path("total").asInt()).isEqualTo(4);
    var g = c.sim("/sim/groups/symbol", "group", "real\\standard", "symbol", "XAGUSD", "spreadDiff", 3, "commAgent", 7.0).path("answer");
    assertThat(g.path("CommAgent").asDouble()).isEqualTo(7.0);
    var gs = c.api("/api/symbol/get_group", "symbol", "XAGUSD", "group", "real\\standard").path("answer");
    assertThat(gs.path("SpreadDiff").asInt()).isEqualTo(3);
    assertThat(c.api("/api/symbol/get_group", "symbol", "EURUSD", "group", "real\\standard").path("answer").path("CommAgent").asDouble()).isZero();
    // 合约大小改小后，开仓保证金按新值算
    long l = add("real\\standard");
    c.api("/api/trade/balance", "login", l, "type", 2, "balance", 1000);
    c.sim("/sim/trade/open", "login", l, "symbol", "EURUSD", "side", "buy", "lots", 1.0, "price", 1.0);
    assertThat(c.api("/api/user/account/get", "login", l).path("answer").path("Margin").asDouble()).isEqualTo(100.0);
    c.call("DELETE", "/sim/symbols?symbol=XAGUSD", null);
    assertThat(c.api("/api/symbol/total").path("answer").path("total").asInt()).isEqualTo(3);
    c.sim("/sim/groups", "group", "real\\vip");
    assertThat(c.api("/api/group/get", "group", "real\\vip").path("answer").path("Group").asString()).isEqualTo("real\\vip");
    // 后台改组到新组
    c.sim("/sim/admin/user", "login", l, "group", "real\\vip", "leverage", 200);
    var u = c.api("/api/user/get", "login", l).path("answer");
    assertThat(u.path("Group").asString()).isEqualTo("real\\vip");
    assertThat(u.path("Leverage").asInt()).isEqualTo(200);
  }

  // ---- 3 成交 ----

  @Test
  void 指定号和时间_号不按时间递增_INOUT和OUT_BY_事后改删插() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/deals", "login", l, "deal", 900002, "time", 2000, "symbol", "EURUSD", "entry", 1, "volume", 10000);
    c.sim("/sim/deals", "login", l, "deal", 900001, "time", 3000, "symbol", "EURUSD", "entry", 2, "volume", 15000, "volumeClosed", 10000);
    c.sim("/sim/deals", "login", l, "deal", 900003, "time", 1000, "symbol", "EURUSD", "entry", 3, "volume", 10000);
    var page = c.api("/api/deal/get_page", "login", l, "from", 0, "to", 5000).path("answer");
    assertThat(page.get(0).path("Deal").asLong()).isEqualTo(900001);
    assertThat(page.get(0).path("Time").asLong()).isEqualTo(3000);
    assertThat(page.get(0).path("Entry").asInt()).isEqualTo(Model.ENTRY_INOUT);
    assertThat(page.get(0).path("VolumeClosed").asLong()).isEqualTo(10000);
    assertThat(page.get(2).path("Entry").asInt()).isEqualTo(Model.ENTRY_OUT_BY);
    assertThat(c.sim("/sim/deals", "login", l, "deal", 900001).path("retcode").asString()).isEqualTo(Mt5Error.PARAMS);
    // 事后改、删、插（在已拉过的 0～5000 里）
    c.call("PATCH", "/sim/deals/900002", Map.of("volume", 5000, "profit", -3.5));
    c.call("DELETE", "/sim/deals/900003", null);
    c.sim("/sim/deals", "login", l, "time", 1500, "symbol", "EURUSD");
    var again = c.api("/api/deal/get_page", "login", l, "from", 0, "to", 5000).path("answer");
    assertThat(again.size()).isEqualTo(3);
    assertThat(again.get(1).path("Volume").asLong()).isEqualTo(5000);
    assertThat(longs(again, "Deal")).doesNotContain(900003L);
    var events = c.simGet("/sim/events?after=0").path("answer");
    Set<String> types = new HashSet<>();
    events.forEach(e -> types.add(e.path("Type").asString()));
    assertThat(types).contains("DealUpdate", "DealDelete");
  }

  @Test
  void 晚N秒才查得到() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/clock", "utc", "2026-12-09T10:00:00Z");
    long t = c.api("/api/time/server").path("answer").path("Time").asLong();
    c.sim("/sim/deals", "login", l, "deal", 5, "symbol", "EURUSD", "visibleAfterSeconds", 90);
    assertThat(c.api("/api/deal/get_page", "login", l, "from", t - 10, "to", t + 10).path("answer").size()).isZero();
    assertThat(c.api("/api/deal/get", "ticket", 5).path("retcode").asString()).isEqualTo(Mt5Error.NOT_FOUND);
    c.sim("/sim/clock", "advanceSeconds", 90);
    assertThat(c.api("/api/deal/get_page", "login", l, "from", t - 10, "to", t + 10).path("answer").size()).isEqualTo(1);
  }

  @Test
  void 同一秒1001笔_按页拉不漏不重() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/deals/bulk", "login", l, "count", 1001, "symbol", "EURUSD", "time", 7000);
    Set<Long> seen = new HashSet<>();
    int pages = 0;
    for (int off = 0; ; off += 1000) {
      var p = c.api("/api/deal/get_batch", "group", "real*", "from", 7000, "to", 7000, "offset", off, "total", 1000).path("answer");
      pages++;
      p.forEach(d -> seen.add(d.path("Deal").asLong()));
      if (p.size() < 1000) break;
    }
    assertThat(pages).isEqualTo(2);
    assertThat(seen).hasSize(1001);
  }

  @Test
  void 组掩码两种语义可切换() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/deals", "login", l, "symbol", "EURUSD", "time", 100);
    c.sim("/sim/admin/user", "login", l, "group", "demo\\standard");
    // 按现在的组：账号已移出 real，换组前的成交拉不到（技术方案 4.4 说的漏拉）
    assertThat(c.api("/api/deal/get_batch", "group", "real*", "from", 0, "to", 200).path("answer").size()).isZero();
    c.sim("/sim/mask-mode", "mode", "at_deal");
    assertThat(c.api("/api/deal/get_batch", "group", "real*", "from", 0, "to", 200).path("answer").size()).isEqualTo(1);
  }

  // ---- 4 余额 ----

  @Test
  void 同备注两条_非0码但执行了_执行后断连接() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/admin/balance", "login", l, "amount", 50, "comment", "CRM#W2M-261209-000001");
    c.sim("/sim/admin/balance", "login", l, "amount", 50, "comment", "CRM#W2M-261209-000001");
    assertThat(c.api("/api/user/get", "login", l).path("answer").path("Balance").asDouble()).isEqualTo(100.0);

    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "retcode_after", "retcode", "10006 Rejected", "times", 1);
    var r = c.api("/api/trade/balance", "login", l, "type", 2, "balance", 10, "comment", "CRM#W2M-261209-000002");
    assertThat(r.path("retcode").asString()).isEqualTo("10006 Rejected");
    assertThat(c.api("/api/user/get", "login", l).path("answer").path("Balance").asDouble()).isEqualTo(110.0);

    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "drop_after", "times", 1);
    assertThatThrownBy(() -> c.api("/api/trade/balance", "login", l, "type", 2, "balance", 5, "comment", "CRM#W2M-261209-000003"))
        .isInstanceOf(java.io.IOException.class);
    assertThat(c.api("/api/user/get", "login", l).path("answer").path("Balance").asDouble()).isEqualTo(115.0);
  }

  // ---- 5 时间 ----

  @Test
  void 时钟可设_偏差_突变_TimeZone两种语义_往返慢和暂时不可用() throws Exception {
    c.sim("/sim/clock", "utc", "2026-07-01T00:00:00Z");
    var t = c.api("/api/time/server").path("answer");
    assertThat(t.path("TimeZone").asInt()).isEqualTo(180);
    c.sim("/sim/clock", "timeZone", "west");
    assertThat(c.api("/api/time/server").path("answer").path("TimeZone").asInt()).isEqualTo(-180);
    c.sim("/sim/clock", "advanceSeconds", -3600);
    assertThat(c.api("/api/time/server").path("answer").path("Time").asLong()).isEqualTo(t.path("Time").asLong() - 3600);
    c.call("DELETE", "/sim/clock", null);
    c.sim("/sim/clock", "skewSeconds", 30);
    long sim = c.api("/api/time/server").path("answer").path("Time").asLong();
    long real = java.time.Instant.now().getEpochSecond() + new ServerClock(new SimProperties(1, "NY_PLUS_7", List.of(), Map.of(), 1, true, List.of()))
        .offsetSeconds(java.time.Instant.now());
    assertThat(sim - real).isBetween(28L, 32L);

    c.sim("/sim/faults", "path", "/api/time/server", "mode", "delay_before", "delayMs", 2100, "times", 1);
    long t0 = System.nanoTime();
    c.api("/api/time/server");
    assertThat((System.nanoTime() - t0) / 1_000_000).isGreaterThanOrEqualTo(2000);
    c.sim("/sim/faults", "path", "/api/time/server", "mode", "error", "status", 503, "times", 1);
    assertThatThrownBy(() -> c.api("/api/time/server")).isInstanceOf(SimClient.HttpError.class);
  }

  // ---- 6 账号 ----

  @Test
  void 指定或不指定登录号_备注字段() throws Exception {
    long auto = add("real\\standard");
    long fixed = add("real\\standard", "login", 5100231, "comment", "crm:OPN-261209-000001");
    assertThat(auto).isEqualTo(100001);
    assertThat(fixed).isEqualTo(5100231);
    assertThat(c.api("/api/user/get", "login", fixed).path("answer").path("Comment").asString()).isEqualTo("crm:OPN-261209-000001");
    assertThat(c.api("/api/user/add", "login", 5100231, "group", "real\\standard", "leverage", 100, "pass_main", "Main1234",
        "pass_investor", "Inv12345").path("retcode").asString()).isEqualTo(Mt5Error.USER_EXISTS);
    c.api("/api/user/update", "login", fixed, "comment", "改过");
    assertThat(c.api("/api/user/get", "login", fixed).path("answer").path("Comment").asString()).isEqualTo("改过");
  }

  // ---- 造异常覆盖全部命令 ----

  @Test
  void 未登录_会话过期_翻页中途断() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/faults", "path", "*", "mode", "retcode", "retcode", "8 Not authorized", "times", 1);
    assertThat(c.api("/api/user/logins", "group", "*").path("retcode").asString()).isEqualTo("8 Not authorized");
    assertThat(c.api("/api/user/logins", "group", "*").path("retcode").asString()).isEqualTo("0 Done");

    c.sim("/sim/deals/bulk", "login", l, "count", 1500, "symbol", "EURUSD", "time", 10);
    c.sim("/sim/faults", "path", "/api/deal/get_batch", "mode", "retcode", "retcode", "1 Session expired", "skip", 1, "times", 1);
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 0).path("answer").size()).isEqualTo(1000);
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 1000).path("retcode").asString()).isEqualTo("1 Session expired");
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 1000).path("answer").size()).isEqualTo(500);
  }

  private static List<Long> longs(JsonNode arr) {
    List<Long> out = new ArrayList<>();
    arr.forEach(x -> out.add(x.asLong()));
    return out;
  }

  private static List<Long> longs(JsonNode arr, String field) {
    List<Long> out = new ArrayList<>();
    arr.forEach(x -> out.add(x.path(field).asLong()));
    return out;
  }
}
