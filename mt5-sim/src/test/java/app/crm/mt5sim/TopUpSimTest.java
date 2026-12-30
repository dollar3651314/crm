package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * TopUP 模拟器（crm-demo-env#1）：按 crm-app 的 TopUpSigner 同样的规则验签（这里用例自己算签名，不借模拟器的代码），
 * 到账、打款的回调签名对（ts\nbody）；拒绝类都核对真被拒、没有副作用（没建客户、没记付款、没发回调）。
 */
class TopUpSimTest {
  static final String KEY = "sim-key-for-tests";
  static final String SECRET = "sim-secret-for-tests";
  static final JsonMapper JSON = JsonMapper.builder().build();

  record Callback(String ts, String sig, String eventId, String body) {}

  HttpServer crm;
  final List<Callback> callbacks = new CopyOnWriteArrayList<>();
  volatile int reply = 200;
  TopUpSim sim;
  final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void setUp() throws Exception {
    crm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 10);
    crm.createContext("/api/webhook/topup/deposit", ex -> {
      callbacks.add(new Callback(ex.getRequestHeaders().getFirst("X-TopUP-Timestamp"), ex.getRequestHeaders().getFirst("X-TopUP-Signature"),
          ex.getRequestHeaders().getFirst("X-TopUP-Event-Id"), new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
      byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
      ex.sendResponseHeaders(reply, b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    crm.start();
    sim = new TopUpSim(-1, "127.0.0.1", KEY, SECRET, "http://127.0.0.1:" + crm.getAddress().getPort() + "/api/webhook/topup/deposit", 50);
    sim.start();
  }

  @AfterEach
  void tearDown() {
    sim.stop();
    crm.stop(0);
  }

  static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  static String hmac(String secret, String data) throws Exception {
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    return hex(m.doFinal(data.getBytes(StandardCharsets.UTF_8)));
  }

  static String sha256(String s) throws Exception {
    return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
  }

  HttpResponse<String> call(String method, String pathAndQuery, String body, String key, String secret, long ts, String idem) throws Exception {
    String b = body == null ? "" : body;
    String sig = hmac(secret, String.join("\n", String.valueOf(ts), method, pathAndQuery, sha256(b)));
    HttpRequest.Builder r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + sim.port() + pathAndQuery)).header("X-TopUP-Key", key)
        .header("X-TopUP-Timestamp", String.valueOf(ts)).header("X-TopUP-Signature", sig).header("Content-Type", "application/json");
    if (idem != null) r.header("Idempotency-Key", idem);
    r.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(b));
    return http.send(r.build(), HttpResponse.BodyHandlers.ofString());
  }

  HttpResponse<String> call(String method, String pathAndQuery, String body, String idem) throws Exception {
    return call(method, pathAndQuery, body, KEY, SECRET, Instant.now().getEpochSecond(), idem);
  }

  @Test
  void 签名不对_Key不对_时间戳过期_没带幂等键都拒绝_什么都不建() throws Exception {
    long now = Instant.now().getEpochSecond();
    String body = "{\"customer_id\":\"CDEMO1\"}";
    assertThat(call("POST", "/api/v1/customers", body, KEY, "wrong-secret", now, "idem-0001").statusCode()).isEqualTo(401);
    assertThat(call("POST", "/api/v1/customers", body, "wrong-key", SECRET, now, "idem-0002").statusCode()).isEqualTo(401);
    assertThat(call("POST", "/api/v1/customers", body, KEY, SECRET, now - 301, "idem-0003").statusCode()).isEqualTo(401);
    assertThat(call("POST", "/api/v1/customers", body, KEY, SECRET, now, null).statusCode()).isEqualTo(400);
    assertThat(call("POST", "/api/v1/customers", body, KEY, SECRET, now, "short").statusCode()).isEqualTo(400);
    // 被拒的请求都没建客户：查这个客户 404；没给它地址就不能假装转账
    assertThat(call("GET", "/api/v1/customers?customer_id=CDEMO1", null, null).statusCode()).isEqualTo(404);
    assertThatThrownBy(() -> sim.deposit("CDEMO1", "TRC20", "100")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("还没在门户的入金页取过地址");
    assertThat(callbacks).isEmpty();
    assertThat(sim.state().get("deposits")).asList().isEmpty();
  }

  @Test
  void 建客户_取地址_假装转账_回调签名对_crm回什么记什么() throws Exception {
    assertThat(call("POST", "/api/v1/customers", "{\"customer_id\":\"CDEMO2\"}", "idem-1001").statusCode()).isEqualTo(200);
    assertThat(call("POST", "/api/v1/orders", "{\"customer_id\":\"CDEMO2\",\"chain\":\"tron\",\"amount\":\"1\"}", "idem-1002").statusCode())
        .as("和真 TopUP 现状一样：订单模式关着，但地址生成了").isEqualTo(403);
    JsonNode cust = JSON.readTree(call("GET", "/api/v1/customers?customer_id=CDEMO2", null, null).body());
    assertThat(cust.path("addresses").get(0).path("address").asString()).isEqualTo(TopUpSim.addressOf("CDEMO2", "tron"));

    TopUpSim.Delivery d = sim.deposit("CDEMO2", "TRC20", "1000.5");
    assertThat(d.status()).isEqualTo(200);
    assertThat(callbacks).hasSize(1);
    Callback cb = callbacks.get(0);
    assertThat(cb.sig()).as("回调签名 = HMAC-SHA256(签名密钥, 时间戳 \\n 原文)").isEqualTo(hmac(SECRET, cb.ts() + "\n" + cb.body()));
    assertThat(cb.eventId()).isEqualTo(d.eventId());
    JsonNode body = JSON.readTree(cb.body());
    assertThat(body.path("type").asString()).isEqualTo("deposit");
    assertThat(body.path("data").path("customer_id").asString()).isEqualTo("CDEMO2");
    assertThat(body.path("data").path("address").asString()).isEqualTo(TopUpSim.addressOf("CDEMO2", "tron"));
    assertThat(body.path("data").path("amount").asString()).isEqualTo("1000.50");

    // crm-app 拒收：模拟器照实记下状态码，不吞
    reply = 422;
    assertThat(sim.deposit("CDEMO2", "TRC20", "5").status()).isEqualTo(422);
    // 参数不对：不记账、不发回调
    int before = callbacks.size();
    for (String[] bad : new String[][] {{"CDEMO2", "DOGE", "5"}, {"CDEMO2", "TRC20", "0"}, {"CDEMO2", "TRC20", "1.1234567"}, {"CDEMO2", "TRC20", "0.5"},
        {"C DEMO", "TRC20", "5"}}) {
      assertThatThrownBy(() -> sim.deposit(bad[0], bad[1], bad[2])).as(String.join(",", bad)).isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(callbacks).hasSize(before);
    assertThat(sim.state().get("deposits")).asList().hasSize(2);
  }

  @Test
  void 打款_先pending_过一会儿completed并发回调_同一个幂等键重放回原结果_换内容冲突() throws Exception {
    String body = "{\"kind\":\"payout\",\"chain\":\"tron\",\"to\":\"TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7\",\"amount\":\"200.00\",\"customer_id\":\"CDEMO3\"}";
    HttpResponse<String> r = call("POST", "/api/v1/withdrawals", body, "idem-2001");
    assertThat(r.statusCode()).isEqualTo(200);
    JsonNode p = JSON.readTree(r.body());
    assertThat(p.path("status").asString()).isEqualTo("pending");
    String no = p.path("withdrawal_no").asString();
    assertThat(call("POST", "/api/v1/withdrawals", body, "idem-2001").body()).as("同一个幂等键：原样回").isEqualTo(r.body());
    assertThat(call("POST", "/api/v1/withdrawals", body.replace("200.00", "300.00"), "idem-2001").statusCode()).isEqualTo(409);
    for (int i = 0; i < 100 && sim.payoutsAcknowledged() < 1; i++) Thread.sleep(50);
    assertThat(sim.payoutsAcknowledged()).isEqualTo(1);
    Callback cb = callbacks.get(callbacks.size() - 1);
    assertThat(cb.sig()).isEqualTo(hmac(SECRET, cb.ts() + "\n" + cb.body()));
    JsonNode ev = JSON.readTree(cb.body());
    assertThat(ev.path("type").asString()).isEqualTo("withdrawal.updated");
    assertThat(ev.path("data").path("status").asString()).isEqualTo("completed");
    assertThat(ev.path("data").path("txid").asString()).isNotBlank();
    JsonNode q = JSON.readTree(call("GET", "/api/v1/withdrawals?withdrawal_no=" + no, null, null).body());
    assertThat(q.path("status").asString()).isEqualTo("completed");
    assertThat(sim.state().get("payouts")).asList().hasSize(1);
    // 地址、类型不对：422，不记付款
    assertThat(call("POST", "/api/v1/withdrawals", body.replace("TLa2f6", "XLa2f6"), "idem-2002").statusCode()).isEqualTo(422);
    assertThat(call("POST", "/api/v1/withdrawals", body.replace("payout", "sweep"), "idem-2003").statusCode()).isEqualTo(422);
    assertThat(sim.state().get("payouts")).asList().hasSize(1);
  }

  @Test
  void 回调重放_同一个事件号同样的data重新签名_换金额只改amount和credited_没有这个事件号不发() throws Exception {
    assertThat(call("POST", "/api/v1/customers", "{\"customer_id\":\"CDEMO4\"}", "idem-4001").statusCode()).isEqualTo(200);
    TopUpSim.Delivery first = sim.deposit("CDEMO4", "TRC20", "10.123456");
    JsonNode a = JSON.readTree(callbacks.get(0).body());
    assertThat(a.path("data").path("amount").asString()).as("实付原样 6 位小数").isEqualTo("10.123456");

    TopUpSim.Delivery again = sim.replay(first.eventId(), null);
    assertThat(again.eventId()).isEqualTo(first.eventId());
    assertThat(again.status()).isEqualTo(200);
    assertThat(callbacks).hasSize(2);
    Callback cb = callbacks.get(1);
    assertThat(cb.eventId()).as("请求头里的事件号也一样").isEqualTo(first.eventId());
    assertThat(cb.sig()).isEqualTo(hmac(SECRET, cb.ts() + "\n" + cb.body()));
    JsonNode b = JSON.readTree(cb.body());
    assertThat(b.path("id").asString()).isEqualTo(first.eventId());
    assertThat(b.path("type").asString()).isEqualTo("deposit");
    assertThat(b.path("data")).as("data 和第一次一字不差").isEqualTo(a.path("data"));
    assertThat(sim.state().get("deposits")).as("重放不记新的到账").asList().hasSize(1);

    TopUpSim.Delivery diff = sim.replay(first.eventId(), "20");
    assertThat(diff.eventId()).isEqualTo(first.eventId());
    JsonNode c = JSON.readTree(callbacks.get(2).body());
    assertThat(c.path("data").path("amount").asString()).isEqualTo("20.00");
    assertThat(c.path("data").path("credited").asString()).isEqualTo("20.00");
    assertThat(c.path("data").path("txid").asString()).as("别的不变").isEqualTo(a.path("data").path("txid").asString());
    assertThat(sim.replay(first.eventId(), null).status()).isEqualTo(200);
    assertThat(JSON.readTree(callbacks.get(3).body()).path("data").path("amount").asString()).as("换金额那次不改记下的原文").isEqualTo("10.123456");

    int before = callbacks.size();
    assertThatThrownBy(() -> sim.replay("evt_nosuch", null)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有这个到账回调");
    assertThatThrownBy(() -> sim.replay(null, null)).isInstanceOf(IllegalArgumentException.class);
    for (String bad : new String[] {"0", "-1", "abc", "1.1234567"}) {
      assertThatThrownBy(() -> sim.replay(first.eventId(), bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
    }
    // 打款完成的回调不能当到账重放
    String body = "{\"kind\":\"payout\",\"chain\":\"tron\",\"to\":\"TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7\",\"amount\":\"5.00\",\"customer_id\":\"CDEMO4\"}";
    assertThat(call("POST", "/api/v1/withdrawals", body, "idem-4002").statusCode()).isEqualTo(200);
    for (int i = 0; i < 100 && sim.payoutsAcknowledged() < 1; i++) Thread.sleep(50);
    String wdEvent = callbacks.get(callbacks.size() - 1).eventId();
    int afterPayout = callbacks.size();
    assertThatThrownBy(() -> sim.replay(wdEvent, null)).isInstanceOf(IllegalArgumentException.class);
    assertThat(callbacks).hasSize(afterPayout);
    assertThat(afterPayout).as("被拒的重放一个都没发").isEqualTo(before + 1);
  }

  @Test
  void 暂停服务_下单查状态都回503_什么都不建_回调照发_退出后照常() throws Exception {
    assertThat(call("POST", "/api/v1/customers", "{\"customer_id\":\"CDEMO5\"}", "idem-5001").statusCode()).isEqualTo(200);
    assertThat(sim.setPaused(true)).isFalse();
    assertThat(sim.state().get("paused")).isEqualTo(true);
    String wd = "{\"kind\":\"payout\",\"chain\":\"tron\",\"to\":\"TLa2f6VPqDgRE67v1736s7bJ8Ray5wYjU7\",\"amount\":\"5.00\",\"customer_id\":\"CDEMO5\"}";
    for (String[] r : new String[][] {{"POST", "/api/v1/customers", "{\"customer_id\":\"CDEMO6\"}"}, {"POST", "/api/v1/orders", "{\"customer_id\":\"CDEMO5\",\"chain\":\"eth\"}"},
        {"POST", "/api/v1/withdrawals", wd}, {"GET", "/api/v1/customers?customer_id=CDEMO5", null}, {"GET", "/api/v1/deposits?customer_id=CDEMO5", null},
        {"GET", "/api/v1/withdrawals?withdrawal_no=WD-1", null}, {"GET", "/api/v1/balance", null}}) {
      HttpResponse<String> res = call(r[0], r[1], r[2], r[0].equals("POST") ? "idem-p-" + r[1].length() + r[0] : null);
      assertThat(res.statusCode()).as(r[0] + " " + r[1]).isEqualTo(503);
      assertThat(JSON.readTree(res.body()).path("error").path("code").asString()).isEqualTo("service_unavailable");
    }
    // 签名不对的也是 503（维护在验签之前）
    assertThat(call("POST", "/api/v1/customers", "{}", KEY, "wrong", Instant.now().getEpochSecond(), "idem-5009").statusCode()).isEqualTo(503);
    // 暂停期间被挡的请求什么都没建：没有新客户、没有地址、没有付款；幂等记录也没留（退出后同一个幂等键照常建）
    assertThat(sim.state().get("customers")).isEqualTo(1);
    assertThat(sim.state().get("payouts")).asList().isEmpty();
    // 到账回调照发（客户转账不受 TopUP 维护影响）
    assertThat(sim.deposit("CDEMO5", "TRC20", "3").status()).isEqualTo(200);

    assertThat(sim.setPaused(false)).isTrue();
    assertThat(sim.state().get("paused")).isEqualTo(false);
    assertThat(call("POST", "/api/v1/withdrawals", wd, "idem-p-" + "/api/v1/withdrawals".length() + "POST").statusCode()).as("同一个幂等键：暂停时没记，现在照常建").isEqualTo(200);
    assertThat(call("GET", "/api/v1/customers?customer_id=CDEMO5", null, null).statusCode()).isEqualTo(200);
    assertThat(call("POST", "/api/v1/orders", "{\"customer_id\":\"CDEMO5\",\"chain\":\"eth\"}", "idem-5010").statusCode()).isEqualTo(403);
    sim.setPaused(true);
    sim.reset();
    assertThat(sim.paused()).as("reset（/sim/reset）也退出暂停").isFalse();
  }

  @Test
  void 控制接口_pause只认布尔值_replay没这个事件号400_没启动409() throws Exception {
    TopUpSimController c = new TopUpSimController(sim);
    for (Object bad : new Object[] {"true", 1, null}) {
      java.util.Map<String, Object> body = new java.util.HashMap<>();
      body.put("paused", bad);
      assertThat(c.pause(body).getStatusCode().value()).as(String.valueOf(bad)).isEqualTo(400);
      assertThat(sim.paused()).as("被拒不改").isFalse();
    }
    assertThat(c.pause(null).getStatusCode().value()).isEqualTo(400);
    var on = c.pause(java.util.Map.of("paused", true));
    assertThat(on.getStatusCode().value()).isEqualTo(200);
    assertThat(on.getBody().get("answer")).isEqualTo(java.util.Map.of("paused", true, "was", false));
    assertThat(sim.paused()).isTrue();
    assertThat(c.replay(java.util.Map.of("eventId", "evt_nosuch")).getStatusCode().value()).isEqualTo(400);
    assertThat(callbacks).as("没发").isEmpty();
    TopUpSim off = new TopUpSim(-1, "127.0.0.1", "", SECRET, "", 0);
    assertThat(new TopUpSimController(off).replay(java.util.Map.of("eventId", "evt_1")).getStatusCode().value()).isEqualTo(409);
  }

  @Test
  void 按crm库补客户登记_列出缺的_补上后能假装转账_重复执行不动_禁用客户一样补() throws Exception {
    // 模拟器从空开始（卷丢了）：crm 库里 3 条地址（CDEMO5 两条链、CDEMO6 是禁用客户），模拟器里一个都没有
    List<TopUpSim.CrmAddress> crmRows = List.of(new TopUpSim.CrmAddress("CDEMO5", "TRC20", TopUpSim.addressOf("CDEMO5", "tron")),
        new TopUpSim.CrmAddress("CDEMO5", "ERC20", TopUpSim.addressOf("CDEMO5", "eth")),
        new TopUpSim.CrmAddress("CDEMO6", "TRC20", TopUpSim.addressOf("CDEMO6", "tron")));
    assertThatThrownBy(() -> sim.deposit("CDEMO5", "TRC20", "10")).hasMessageContaining("还没在门户的入金页取过地址");
    var check = sim.checkCustomers(crmRows);
    assertThat(check.get("missing")).asList().hasSize(3);
    assertThat(check.get("mismatched")).asList().isEmpty();
    assertThat(check.get("total")).isEqualTo(3);
    assertThat(sim.state().get("customers")).as("只核对、不补").isEqualTo(0);

    long mod = sim.mod();
    var r = sim.restoreCustomers(crmRows);
    assertThat(r.get("added")).asList().hasSize(3);
    assertThat(r.get("skipped")).isEqualTo(0);
    assertThat(r.get("mismatched")).asList().isEmpty();
    assertThat(sim.mod()).as("补了要落盘").isGreaterThan(mod);
    assertThat(sim.state().get("customers")).isEqualTo(2);
    JsonNode cust = JSON.readTree(call("GET", "/api/v1/customers?customer_id=CDEMO5", null, null).body());
    assertThat(cust.path("addresses").findValuesAsString("address")).as("两条链的地址都登记上、和 crm 库里的一样")
        .containsExactlyInAnyOrder(TopUpSim.addressOf("CDEMO5", "tron"), TopUpSim.addressOf("CDEMO5", "eth"));
    assertThat(JSON.readTree(call("GET", "/api/v1/customers?customer_id=CDEMO6", null, null).body()).path("addresses").get(0).path("address").asString())
        .isEqualTo(TopUpSim.addressOf("CDEMO6", "tron"));
    TopUpSim.Delivery d = sim.deposit("CDEMO5", "TRC20", "10");
    assertThat(d.status()).isEqualTo(200);
    assertThat(JSON.readTree(callbacks.get(0).body()).path("data").path("address").asString()).isEqualTo(TopUpSim.addressOf("CDEMO5", "tron"));

    // 重复执行：都已登记，不动、不落盘
    mod = sim.mod();
    var again = sim.restoreCustomers(crmRows);
    assertThat(again.get("added")).asList().isEmpty();
    assertThat(again.get("skipped")).isEqualTo(3);
    assertThat(sim.mod()).isEqualTo(mod);
    assertThat(sim.checkCustomers(crmRows).get("missing")).asList().isEmpty();

    // 已登记了一部分（客户在、少一条链）→ 只补少的那条
    sim.reset();
    assertThat(call("POST", "/api/v1/orders", "{\"customer_id\":\"CDEMO5\",\"chain\":\"tron\",\"amount\":\"1\"}", "idem-5001").statusCode()).isEqualTo(403);
    var part = sim.restoreCustomers(crmRows);
    assertThat(part.get("added")).asList().extracting(x -> (Object) ((java.util.Map<?, ?>) x).get("chain")).containsExactlyInAnyOrder("ERC20", "TRC20");
    assertThat(part.get("added")).asList().extracting(x -> (Object) ((java.util.Map<?, ?>) x).get("customerId")).containsExactlyInAnyOrder("CDEMO5", "CDEMO6");
    assertThat(part.get("skipped")).isEqualTo(1);
  }

  @Test
  void 按crm库补客户登记_有一条地址对不上就一条都不补_列出来_绝不覆盖() throws Exception {
    // 模拟器里 CDEMO7 已经登记（tron），crm 库里的另一位客户地址被改过（和算法对不上）
    assertThat(call("POST", "/api/v1/orders", "{\"customer_id\":\"CDEMO7\",\"chain\":\"tron\",\"amount\":\"1\"}", "idem-6001").statusCode()).isEqualTo(403);
    String other = TopUpSim.addressOf("CDEMO9", "tron");
    List<TopUpSim.CrmAddress> rows = List.of(new TopUpSim.CrmAddress("CDEMO8", "TRC20", TopUpSim.addressOf("CDEMO8", "tron")),
        new TopUpSim.CrmAddress("CDEMO7", "ERC20", TopUpSim.addressOf("CDEMO7", "eth")),
        new TopUpSim.CrmAddress("CDEMO10", "TRC20", other));
    long mod = sim.mod();
    var r = sim.restoreCustomers(rows);
    assertThat(r.get("added")).asList().isEmpty();
    assertThat(r.get("mismatched")).asList().hasSize(1);
    @SuppressWarnings("unchecked")
    var bad = (java.util.Map<String, String>) ((List<?>) r.get("mismatched")).get(0);
    assertThat(bad).containsEntry("customerId", "CDEMO10").containsEntry("chain", "TRC20").containsEntry("address", other)
        .containsEntry("expected", TopUpSim.addressOf("CDEMO10", "tron")).containsEntry("reason", "按模拟器的算法算出的地址和 crm 库里的不一样");
    assertThat(sim.mod()).as("没改、不落盘").isEqualTo(mod);
    assertThat(sim.state().get("customers")).as("对得上的 CDEMO8 也没补").isEqualTo(1);
    assertThat(call("GET", "/api/v1/customers?customer_id=CDEMO8", null, null).statusCode()).isEqualTo(404);
    assertThat(JSON.readTree(call("GET", "/api/v1/customers?customer_id=CDEMO7", null, null).body()).path("addresses")).as("CDEMO7 没多出 ERC20").hasSize(1);
    assertThatThrownBy(() -> sim.deposit("CDEMO10", "TRC20", "10")).hasMessageContaining("还没在门户的入金页取过地址");
    assertThat(callbacks).isEmpty();

    // 其他对不上的：客户号、链不认识；模拟器里已登记的地址和 crm 的不一样（模拟器按 crm 的地址比，不覆盖已登记的）
    var check = sim.checkCustomers(List.of(new TopUpSim.CrmAddress("C DEMO", "TRC20", "T1"), new TopUpSim.CrmAddress("CDEMO7", "DOGE", "x"),
        new TopUpSim.CrmAddress("CDEMO7", "TRC20", other)));
    assertThat(check.get("missing")).asList().isEmpty();
    assertThat(check.get("mismatched")).asList().extracting(x -> (Object) ((java.util.Map<?, ?>) x).get("reason"))
        .containsExactly("客户号格式不对", "链不认识（只认 TRC20、ERC20、BSC）", "按模拟器的算法算出的地址和 crm 库里的不一样");
    // 模拟器里已登记的地址和 crm 不一样：只有状态文件被改过才会这样（算法是确定的），照样拒、列出模拟器里的那个
    sim.restore(stateWith(sim, "CDEMO7", "tron", other));
    String want = TopUpSim.addressOf("CDEMO7", "tron");
    var drift = sim.restoreCustomers(List.of(new TopUpSim.CrmAddress("CDEMO7", "TRC20", want)));
    assertThat(drift.get("mismatched")).asList().hasSize(1);
    assertThat((java.util.Map<Object, Object>) ((List<?>) drift.get("mismatched")).get(0)).containsEntry("reason", "模拟器里已登记的地址和 crm 库里的不一样")
        .containsEntry("expected", other);
    assertThat(JSON.readTree(call("GET", "/api/v1/customers?customer_id=CDEMO7", null, null).body()).path("addresses").get(0).path("address").asString())
        .as("不覆盖").isEqualTo(other);
  }

  /** 改状态文件：把某客户某链的地址换成 addr（模拟手改过的 state.json） */
  static TopUpSim.State stateWith(TopUpSim sim, String id, String chain, String addr) {
    TopUpSim.State s = sim.snapshot();
    var cs = new java.util.LinkedHashMap<>(s.customers());
    var m = new java.util.LinkedHashMap<>(cs.getOrDefault(id, java.util.Map.of()));
    m.put(chain, addr);
    cs.put(id, m);
    return new TopUpSim.State(s.seq(), cs, s.payouts(), s.deposits(), s.deliveries(), s.idem(), s.events(), s.paused());
  }

  @Test
  void 控制接口_补客户登记_请求体不对400_对不上409不补_没启动409() throws Exception {
    TopUpSimController c = new TopUpSimController(sim);
    java.util.Map<String, Object> wrongType = new java.util.HashMap<>();
    wrongType.put("customers", List.of(java.util.Map.of("customerId", "CDEMO11", "chain", "TRC20", "address", 5)));
    for (java.util.Map<String, Object> bad : List.of(java.util.Map.<String, Object>of(), java.util.Map.<String, Object>of("customers", "x"), wrongType,
        java.util.Map.<String, Object>of("customers", List.of("x")))) {
      assertThat(c.missingCustomers(bad).getStatusCode().value()).as(bad.toString()).isEqualTo(400);
      assertThat(c.restoreCustomers(bad).getStatusCode().value()).as(bad.toString()).isEqualTo(400);
    }
    assertThat(c.restoreCustomers(null).getStatusCode().value()).isEqualTo(400);
    assertThat(sim.state().get("customers")).isEqualTo(0);
    String good = TopUpSim.addressOf("CDEMO11", "tron");
    var ok = java.util.Map.<String, Object>of("customers", List.of(java.util.Map.of("customerId", "CDEMO11", "chain", "TRC20", "address", good)));
    var miss = c.missingCustomers(ok);
    assertThat(miss.getStatusCode().value()).isEqualTo(200);
    assertThat(((java.util.Map<?, ?>) miss.getBody().get("answer")).get("missing")).asList().hasSize(1);
    var wrong = java.util.Map.<String, Object>of("customers", List.of(java.util.Map.of("customerId", "CDEMO11", "chain", "TRC20", "address", good),
        java.util.Map.of("customerId", "CDEMO12", "chain", "TRC20", "address", good)));
    var refused = c.restoreCustomers(wrong);
    assertThat(refused.getStatusCode().value()).isEqualTo(409);
    assertThat(((java.util.Map<?, ?>) refused.getBody().get("answer")).get("mismatched")).asList().hasSize(1);
    assertThat(sim.state().get("customers")).as("409 一条都不补").isEqualTo(0);
    var done = c.restoreCustomers(ok);
    assertThat(done.getStatusCode().value()).isEqualTo(200);
    assertThat(((java.util.Map<?, ?>) done.getBody().get("answer")).get("added")).asList().hasSize(1);
    assertThat(sim.state().get("customers")).isEqualTo(1);
    TopUpSim off = new TopUpSim(-1, "127.0.0.1", "", SECRET, "", 0);
    assertThat(new TopUpSimController(off).missingCustomers(ok).getStatusCode().value()).isEqualTo(409);
    assertThat(new TopUpSimController(off).restoreCustomers(ok).getStatusCode().value()).isEqualTo(409);
    assertThat(off.state().get("customers")).isEqualTo(0);
  }

  @Test
  void 没有Key或签名密钥就不起() throws Exception {
    TopUpSim off = new TopUpSim(-1, "127.0.0.1", "", SECRET, "", 0);
    off.start();
    assertThat(off.running()).isFalse();
    assertThat(off.port()).isZero();
    off.stop();
    TopUpSim off2 = new TopUpSim(-1, "127.0.0.1", KEY, " ", "", 0);
    off2.start();
    assertThat(off2.running()).isFalse();
    off2.stop();
  }
}
