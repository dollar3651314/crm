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
    // 推断标记计数只增不减：普通接口不加，推断接口加 1
    long before = c.simGet("/sim/inferred-hits").path("answer").path("count").asLong();
    c.raw("/api/user/get?login=" + l);
    assertThat(c.simGet("/sim/inferred-hits").path("answer").path("count").asLong()).isEqualTo(before);
    c.raw("/api/user/logins?group=real*");
    assertThat(c.simGet("/sim/inferred-hits").path("answer").path("count").asLong()).isEqualTo(before + 1);
    assertThat(MarkerFilter.inferredHits()).isGreaterThanOrEqualTo(before + 1);
    var plain = c.raw("/api/user/get?login=" + l);
    assertThat(plain.headers().firstValue(MarkerFilter.SIM_HEADER)).hasValue("1");
    assertThat(plain.headers().firstValue(MarkerFilter.INFERRED_HEADER)).isEmpty();
    // group/get：不带 group（取组名列表）是已有形状；带 group 取组详情是推断（第 15 项）
    assertThat(c.raw("/api/group/get").headers().firstValue(MarkerFilter.INFERRED_HEADER)).isEmpty();
    for (String p : List.of("/api/group/get?group=real%5Cstandard", "/api/group/get?Group=real%5Cstandard")) {
      assertThat(c.raw(p).headers().firstValue(MarkerFilter.INFERRED_HEADER)).as(p).hasValue("1");
    }
  }

  @Test
  void 后台任务来源的推断调用单独计数_不算进用例的计数() throws Exception {
    long before = c.simGet("/sim/inferred-hits").path("answer").path("count").asLong();
    long jobBefore = c.simGet("/sim/inferred-hits").path("answer").path("job").path("deal/get_batch").asLong(0);
    var r = c.raw("/api/deal/get_batch?group=*&from=0&to=9999999999", MarkerFilter.ORIGIN_HEADER, MarkerFilter.JOB_ORIGIN);
    assertThat(r.headers().firstValue(MarkerFilter.INFERRED_HEADER)).as("响应头照样带推断标记").hasValue("1");
    var hits = c.simGet("/sim/inferred-hits").path("answer");
    assertThat(hits.path("count").asLong()).as("不算到用例头上").isEqualTo(before);
    assertThat(hits.path("job").path("deal/get_batch").asLong()).isEqualTo(jobBefore + 1);
    // 别的值不认：照样算用例的
    c.raw("/api/deal/get_batch?group=*&from=0&to=9999999999", MarkerFilter.ORIGIN_HEADER, "test");
    assertThat(c.simGet("/sim/inferred-hits").path("answer").path("count").asLong()).isEqualTo(before + 1);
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
    // tickValue：不给就按 合约大小 × 最小价位 算；给了按给的
    assertThat(symbol("XAGUSD").path("TickValue").asDouble()).isEqualTo(5.0);
    assertThat(symbol("EURUSD").path("TickValue").asDouble()).isEqualTo(10000 * 0.00001, org.assertj.core.data.Offset.offset(1e-9));
    c.sim("/sim/symbols", "symbol", "XAGUSD", "tickValue", 2.5);
    assertThat(symbol("XAGUSD").path("TickValue").asDouble()).isEqualTo(2.5);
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
    // crm-sim-console#2：按成交号只读查一笔（后台测试环境页"查看某笔成交"）；删了的、没有的 → 13 Not found
    var one = c.simGet("/sim/deals/900002");
    assertThat(one.path("answer").path("Deal").asLong()).isEqualTo(900002);
    assertThat(one.path("answer").path("Volume").asLong()).isEqualTo(5000);
    assertThat(one.path("answer").path("Login").asLong()).isEqualTo(l);
    assertThat(c.simGet("/sim/deals/900003").path("retcode").asString()).isEqualTo(Mt5Error.NOT_FOUND);
    assertThat(longs(again, "Deal")).doesNotContain(900003L);
    var events = c.simGet("/sim/events?after=0").path("answer");
    Set<String> types = new HashSet<>();
    events.forEach(e -> types.add(e.path("Type").asString()));
    assertThat(types).contains("DealUpdate", "DealDelete");
  }

  @Test
  void 余额成交晚N秒才查得到_但余额先入账() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/clock", "utc", "2026-12-09T10:00:00Z");
    long t = c.api("/api/time/server").path("answer").path("Time").asLong();
    var r = c.sim("/sim/admin/balance", "login", l, "amount", 50, "comment", "CRM#B2-DELAY", "visibleAfterSeconds", 90);
    long ticket = r.path("answer").path("ticket").asLong();
    // 钱已经入账，但对应成交先查不到，对账要等延迟到点后轮询
    assertThat(c.api("/api/user/account/get", "login", l).path("answer").path("Balance").asDouble()).isEqualTo(50.0);
    assertThat(c.api("/api/deal/get", "ticket", ticket).path("retcode").asString()).isEqualTo(Mt5Error.NOT_FOUND);
    assertThat(c.api("/api/deal/get_page", "login", l, "from", t - 10, "to", t + 1000).path("answer").size()).isZero();
    c.sim("/sim/clock", "advanceSeconds", 90);
    var page = c.api("/api/deal/get_page", "login", l, "from", t - 10, "to", t + 1000).path("answer");
    assertThat(page.size()).isEqualTo(1);
    assertThat(page.get(0).path("Deal").asLong()).isEqualTo(ticket);
    assertThat(page.get(0).path("Comment").asString()).isEqualTo("CRM#B2-DELAY");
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
    // 默认 never：到点查得到了也不推 DealAdd，调用方只能靠轮询补
    assertThat(dealAdds(5)).isZero();
  }

  @Test
  void 晚N秒才查得到_可选到点时补推事件() throws Exception {
    long l = add("real\\standard");
    assertThat(c.sim("/sim/delayed-events", "mode", "on_visible").path("answer").path("mode").asString()).isEqualTo("on_visible");
    c.sim("/sim/clock", "utc", "2026-12-09T10:00:00Z");
    c.sim("/sim/deals", "login", l, "deal", 6, "symbol", "EURUSD", "visibleAfterSeconds", 90);
    assertThat(dealAdds(6)).isZero();
    c.sim("/sim/clock", "advanceSeconds", 89);
    assertThat(dealAdds(6)).isZero();
    c.sim("/sim/clock", "advanceSeconds", 1);
    assertThat(dealAdds(6)).isEqualTo(1);
    c.api("/api/time/server");
    assertThat(dealAdds(6)).isEqualTo(1); // 只推一次
    assertThat(c.sim("/sim/delayed-events", "mode", "sometimes").path("retcode").asString()).isEqualTo(Mt5Error.PARAMS);
  }

  private int dealAdds(long deal) throws Exception {
    int n = 0;
    for (JsonNode e : c.simGet("/sim/events?after=0").path("answer")) {
      if ("DealAdd".equals(e.path("Type").asString()) && e.path("Data").path("Deal").asLong() == deal) n++;
    }
    return n;
  }

  @Test
  void 同一秒1001笔_默认只按时间翻页会卡住_退回逐账号get_page能拉全() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/deals/bulk", "login", l, "count", 1001, "symbol", "EURUSD", "time", 7000);
    assertThat(c.simGet("/sim/session").path("answer").path("valid").asBoolean()).isTrue();
    // 默认 time_only：offset 不认，按时间（同秒按 deal 号）取前 1000 笔；调用方只能把时间起点挪到最后一笔的时间，
    // 而最后一笔还是 7000 秒，于是每次都拿到同样的 1000 笔，第 1001 笔永远拉不到
    var first = c.api("/api/deal/get_batch", "group", "real*", "from", 7000, "to", 7000).path("answer");
    assertThat(first.size()).isEqualTo(Mt5Sim.BATCH_DEALS_MAX);
    long lastTime = first.get(first.size() - 1).path("Time").asLong();
    assertThat(lastTime).isEqualTo(7000);
    var again = c.api("/api/deal/get_batch", "group", "real*", "from", lastTime, "to", 7000, "offset", 1000).path("answer");
    assertThat(longs(again, "Deal")).isEqualTo(longs(first, "Deal"));
    // 卡住时退回 deal/get_page（按账号、offset 翻页）能拉全
    Set<Long> seen = new HashSet<>();
    for (int off = 0; ; off += 100) {
      var p = c.api("/api/deal/get_page", "login", l, "from", 7000, "to", 7000, "offset", off, "total", 100).path("answer");
      p.forEach(d -> seen.add(d.path("Deal").asLong()));
      if (p.size() < 100) break;
    }
    assertThat(seen).hasSize(1001);
    assertThat(c.api("/api/deal/get_total", "login", l, "from", 7000, "to", 7000).path("answer").path("total").asInt()).isEqualTo(1001);
  }

  @Test
  void 同一秒1001笔_切到offset口径按页拉不漏不重() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/deals/bulk", "login", l, "count", 1001, "symbol", "EURUSD", "time", 7000);
    assertThat(c.sim("/sim/batch-paging", "mode", "offset").path("answer").path("mode").asString()).isEqualTo("offset");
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
    assertThat(c.sim("/sim/batch-paging", "mode", "页码").path("retcode").asString()).isEqualTo(Mt5Error.PARAMS);
    c.sim("/sim/reset");
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 1).path("retcode").asString()).isEqualTo("0 Done");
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
    // 同一个备注生成两笔独立的余额 deal（MT5 不按备注去重）
    var bal = c.api("/api/deal/get_page", "login", l, "from", 0, "to", 9_999_999_999L).path("answer");
    assertThat(bal.size()).isEqualTo(2);
    assertThat(bal.get(0).path("Deal").asLong()).isNotEqualTo(bal.get(1).path("Deal").asLong());
    for (JsonNode d : bal) {
      assertThat(d.path("Action").asInt()).isEqualTo(Model.DEAL_BALANCE);
      assertThat(d.path("Comment").asString()).isEqualTo("CRM#W2M-261209-000001");
      assertThat(d.path("Profit").asDouble()).isEqualTo(50.0);
    }
    c.api("/api/trade/balance", "login", l, "type", 3, "balance", 20.5, "comment", "CRM#X");
    var credit = c.api("/api/deal/get_page", "login", l, "from", 0, "to", 9_999_999_999L).path("answer");
    JsonNode cr = null;
    for (JsonNode d : credit) if ("CRM#X".equals(d.path("Comment").asString())) cr = d;
    assertThat(cr).isNotNull();
    assertThat(cr.path("Action").asInt()).isEqualTo(Model.DEAL_CREDIT);
    assertThat(cr.path("Profit").asDouble()).isEqualTo(20.5);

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
  void 未登录_不重新握手一直失败_握手后恢复() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/faults", "path", "*", "mode", "unauthorized", "times", 1);
    assertThat(c.api("/api/user/logins", "group", "*").path("retcode").asString()).isEqualTo("8 Not authorized");
    // 不重新握手：之后每个命令都一直失败（不是"只失败一次"）
    for (int i = 0; i < 3; i++) assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("8 Not authorized");
    var s0 = c.simGet("/sim/session").path("answer");
    assertThat(s0.path("valid").asBoolean()).isFalse();
    assertThat(s0.path("handshakes").asInt()).isZero();
    // 只做 auth/answer 不算握手
    assertThat(c.api("/api/auth/answer").path("retcode").asString()).isEqualTo(Mt5Error.PARAMS);
    assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("8 Not authorized");
    // auth/start → auth/answer 后恢复
    assertThat(c.api("/api/auth/start").path("retcode").asString()).isEqualTo("0 Done");
    assertThat(c.api("/api/auth/answer").path("retcode").asString()).isEqualTo("0 Done");
    assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("0 Done");
    var s1 = c.simGet("/sim/session").path("answer");
    assertThat(s1.path("valid").asBoolean()).isTrue();
    assertThat(s1.path("handshakes").asInt()).isEqualTo(1);
  }

  @Test
  void 会话过期_不重新握手一直失败_握手后恢复_reset清零() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/faults", "path", "/api/deal/get_page", "mode", "session_expired", "times", 1);
    assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("0 Done"); // 别的命令先不受影响
    assertThat(c.api("/api/deal/get_page", "login", l, "from", 0, "to", 1).path("retcode").asString()).isEqualTo("8 Session expired");
    assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("8 Session expired");
    assertThat(c.api("/api/trade/balance", "login", l, "type", 2, "balance", 10).path("retcode").asString()).isEqualTo("8 Session expired");
    assertThat(c.api("/api/user/get", "login", l).path("retcode").asString()).isEqualTo("8 Session expired");
    c.api("/api/auth/start");
    c.api("/api/auth/answer");
    var u = c.api("/api/user/get", "login", l);
    assertThat(u.path("retcode").asString()).isEqualTo("0 Done");
    assertThat(u.path("answer").path("Balance").asDouble()).isZero(); // 会话作废期间的余额操作没执行
    // 可以指定别的 retcode
    c.sim("/sim/faults", "path", "*", "mode", "session_expired", "retcode", "1 Session expired", "times", 1);
    assertThat(c.api("/api/time/server").path("retcode").asString()).isEqualTo("1 Session expired");
    assertThat(c.api("/api/time/server").path("retcode").asString()).isEqualTo("1 Session expired");
    c.api("/api/auth/start");
    c.api("/api/auth/answer");
    assertThat(c.simGet("/sim/session").path("answer").path("handshakes").asInt()).isEqualTo(2);
    c.sim("/sim/reset");
    assertThat(c.simGet("/sim/session").path("answer").path("handshakes").asInt()).isZero();
  }

  @Test
  void 翻页中途断() throws Exception {
    long l = add("real\\standard");
    c.sim("/sim/batch-paging", "mode", "offset");
    c.sim("/sim/deals/bulk", "login", l, "count", 1500, "symbol", "EURUSD", "time", 10);
    c.sim("/sim/faults", "path", "/api/deal/get_batch", "mode", "retcode", "retcode", "1 Session expired", "skip", 1, "times", 1);
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 0).path("answer").size()).isEqualTo(1000);
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 1000).path("retcode").asString()).isEqualTo("1 Session expired");
    assertThat(c.api("/api/deal/get_batch", "group", "*", "from", 0, "to", 20, "offset", 1000).path("answer").size()).isEqualTo(500);
  }

  private JsonNode symbol(String name) throws Exception {
    int n = c.api("/api/symbol/total").path("answer").path("total").asInt();
    for (int i = 0; i < n; i++) {
      var s = c.api("/api/symbol/next", "index", i).path("answer");
      if (name.equals(s.path("Symbol").asString())) return s;
    }
    throw new AssertionError("没有品种 " + name);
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
