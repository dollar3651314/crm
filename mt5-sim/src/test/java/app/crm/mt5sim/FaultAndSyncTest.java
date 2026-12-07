package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 异常场景：超时、接口报错、重复事件、MT5 后台直接改余额 / 组 / 杠杆（反向同步、对账标差异）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FaultAndSyncTest {
  @LocalServerPort
  int port;
  SimClient c;
  long login;
  HttpServer receiver;

  @BeforeEach
  void setUp() throws Exception {
    c = new SimClient(port);
    c.sim("/sim/reset");
    login = c.api("/api/user/add", "group", "real\\standard", "leverage", 100, "pass_main", "Main1234", "pass_investor", "Inv12345")
        .path("answer").path("Login").asLong();
  }

  @AfterEach
  void tearDown() {
    if (receiver != null) receiver.stop(0);
  }

  @Test
  void 接口报错时没有入账_重试只入一次() throws Exception {
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "error", "status", 503, "times", 1);
    ExampleGateway gw = new ExampleGateway(c, 2000);
    assertThatThrownBy(() -> gw.balance(login, 100, "DEP1")).hasMessageContaining("503");
    assertThat(gw.findByComment(login, "CRM#DEP1")).isNull();
    assertThat(gw.balance(login, 100, "DEP1")).isPositive();
    assertThat(gw.balance(login, 100, "DEP1")).isPositive();
    assertThat(c.api("/api/user/account/get", "login", login).path("answer").path("Balance").asDouble()).isEqualTo(100.0);
  }

  @Test
  void 请求晚到_超时当下查不到_稍后才出现() throws Exception {
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "delay_before", "delayMs", 1500, "times", 1);
    assertThatThrownBy(() -> c.apiT("/api/trade/balance", 300, "login", login, "type", 2, "balance", 50, "comment", "CRM#DEP2"))
        .isInstanceOf(HttpTimeoutException.class);
    ExampleGateway gw = new ExampleGateway(c, 2000);
    // 超时后马上查：还没有 → 状态不明，不能当失败再调一次（否则会入两次）
    assertThat(gw.findByComment(login, "CRM#DEP2")).isNull();
    Thread.sleep(2500);
    assertThat(gw.findByComment(login, "CRM#DEP2")).isNotNull();
  }

  @Test
  void MT5后台直接改余额和杠杆_事件带来源_对账能标出差异() throws Exception {
    ExampleGateway gw = new ExampleGateway(c, 2000);
    gw.balance(login, 500, "DEP3");
    c.sim("/sim/admin/balance", "login", login, "amount", 88.0, "comment", "bonus by dealer");
    c.sim("/sim/admin/user", "login", login, "leverage", 50);

    JsonNode events = c.simGet("/sim/events?after=0").path("answer");
    long manualDeals = 0;
    boolean leverageChanged = false;
    for (JsonNode e : events) {
      if ("DealAdd".equals(e.path("Type").asString()) && "manager".equals(e.path("Data").path("Source").asString())) manualDeals++;
      if ("UserUpdate".equals(e.path("Type").asString()) && e.path("Data").path("Leverage").asInt() == 50) leverageChanged = true;
    }
    assertThat(manualDeals).isEqualTo(1);
    assertThat(leverageChanged).isTrue();

    // 对账：MT5 里的余额 deal，备注不是 crm 单号的，就是"MT5 侧直接改动"，标差异交人工认领
    List<JsonNode> unknown = gw.deals(login, 0, Long.MAX_VALUE / 2).stream()
        .filter(d -> d.path("Action").asInt() == 2 && !d.path("Comment").asString().startsWith(ExampleGateway.PREFIX)).toList();
    assertThat(unknown).hasSize(1);
    assertThat(unknown.get(0).path("Profit").asDouble()).isEqualTo(88.0);
    assertThat(c.api("/api/user/get", "login", login).path("answer").path("Leverage").asInt()).isEqualTo(50);
  }

  @Test
  void 推送重复事件_按EventId去重() throws Exception {
    List<JsonNode> received = new CopyOnWriteArrayList<>();
    JsonMapper json = JsonMapper.builder().build();
    receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    receiver.createContext("/hook", ex -> {
      received.add(json.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
      ex.sendResponseHeaders(200, -1);
      ex.close();
    });
    receiver.start();
    c.sim("/sim/subscriptions", "url", "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook");
    c.sim("/sim/faults", "path", "events", "mode", "duplicate", "times", 1);

    c.api("/api/trade/balance", "login", login, "type", 2, "balance", 20, "comment", "CRM#DEP4");
    long deadline = System.currentTimeMillis() + 5000;
    while (received.size() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50);

    assertThat(received).hasSize(2);
    Set<Long> ids = new HashSet<>();
    Set<Long> seqs = new HashSet<>();
    for (JsonNode e : received) {
      ids.add(e.path("EventId").asLong());
      seqs.add(e.path("Seq").asLong());
    }
    assertThat(ids).hasSize(1); // 同一件事
    assertThat(seqs).hasSize(2); // 投递了两次
    // 拉取接口里也是两条
    assertThat(c.simGet("/sim/events?after=1").path("answer").size()).isEqualTo(2);
  }
}
