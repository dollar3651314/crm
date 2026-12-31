package app.crm.mt5sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 异常场景：超时、接口报错、重复事件、MT5 后台直接改余额 / 组 / 杠杆（反向同步、对账标差异）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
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
  void HTTP层报错算状态不明_不再发_人工确认后才放行() throws Exception {
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "error", "status", 503, "times", 1);
    ExampleGateway gw = new ExampleGateway(c, 2000);
    assertThat(gw.balance(login, 100, "DEP1")).isEqualTo(-1);
    assertThat(gw.state("DEP1")).isEqualTo(ExampleGateway.State.UNKNOWN);
    // 状态不明时再调：只查，不发给 MT5
    assertThat(gw.balance(login, 100, "DEP1")).isEqualTo(-1);
    assertThat(gw.mt5Calls()).isEqualTo(1);
    assertThat(balance()).isZero();
    // 人工核对 MT5 确实没入账后放行，重发一次入账，之后再调不重复
    gw.resolveNotApplied("DEP1");
    assertThat(gw.balance(login, 100, "DEP1")).isPositive();
    assertThat(gw.balance(login, 100, "DEP1")).isPositive();
    assertThat(gw.mt5Calls()).isEqualTo(2);
    assertThat(balance()).isEqualTo(100.0);
  }

  @Test
  void MT5明确拒绝_释放单号可以重试() throws Exception {
    ExampleGateway gw = new ExampleGateway(c, 2000);
    assertThatThrownBy(() -> gw.balance(login, -50, "WD1")).hasMessageContaining("10019");
    assertThat(gw.state("WD1")).isNull();
    gw.balance(login, 100, "DEP9");
    assertThat(gw.balance(login, -50, "WD1")).isPositive();
    assertThat(balance()).isEqualTo(50.0);
  }

  @Test
  void 同一单号并发只入账一次() throws Exception {
    ExampleGateway gw = new ExampleGateway(c, 5000);
    // 让第一笔在 MT5 里慢一点，保证两个线程真的同时在处理同一单号
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "delay_before", "delayMs", 500, "times", 1);
    int n = 8;
    ExecutorService pool = Executors.newFixedThreadPool(n);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Object>> results = new java.util.ArrayList<>();
    for (int i = 0; i < n; i++) {
      Callable<Object> task = () -> {
        go.await();
        try {
          return gw.balance(login, 100, "D1");
        } catch (ExampleGateway.InProgressException e) {
          return e;
        }
      };
      results.add(pool.submit(task));
    }
    go.countDown();
    int ok = 0;
    int inProgress = 0;
    for (Future<Object> f : results) {
      Object r = f.get();
      if (r instanceof Long t && t > 0) ok++;
      if (r instanceof ExampleGateway.InProgressException) inProgress++;
    }
    pool.shutdown();
    assertThat(ok + inProgress).isEqualTo(n);
    assertThat(gw.mt5Calls()).isEqualTo(1);
    assertThat(balance()).isEqualTo(100.0);
    long balanceDeals = gw.deals(login, 0, Long.MAX_VALUE / 2).stream().filter(d -> d.path("Action").asInt() == 2).count();
    assertThat(balanceDeals).isEqualTo(1);
  }

  @Test
  void 请求晚到_超时后状态不明_重试不再调MT5_稍后确认() throws Exception {
    c.sim("/sim/faults", "path", "/api/trade/balance", "mode", "delay_before", "delayMs", 1500, "times", 1);
    ExampleGateway gw = new ExampleGateway(c, 300);
    // 超时当下按备注查不到 → 状态不明（-1），不能当失败再调（否则会入两次）
    assertThat(gw.balance(login, 50, "DEP2")).isEqualTo(-1);
    assertThat(gw.timeouts()).isEqualTo(1);
    assertThat(gw.state("DEP2")).isEqualTo(ExampleGateway.State.UNKNOWN);
    assertThat(gw.balance(login, 50, "DEP2")).isEqualTo(-1);
    assertThat(gw.mt5Calls()).isEqualTo(1); // 重试没有第二次调用 MT5
    Thread.sleep(2500);
    long ticket = gw.confirm(login, "DEP2");
    assertThat(ticket).isPositive();
    assertThat(gw.state("DEP2")).isEqualTo(ExampleGateway.State.DONE);
    assertThat(gw.balance(login, 50, "DEP2")).isEqualTo(ticket);
    assertThat(gw.mt5Calls()).isEqualTo(1);
    assertThat(balance()).isEqualTo(50.0);
  }

  @Test
  void 回调地址只许本机() throws Exception {
    assertThat(c.sim("/sim/subscriptions", "url", "http://example.com/hook").path("retcode").asString()).isEqualTo("3 Invalid parameters");
    assertThat(c.sim("/sim/subscriptions", "url", "http://169.254.169.254/latest").path("retcode").asString()).isEqualTo("3 Invalid parameters");
    assertThat(SimClient.done(c.sim("/sim/subscriptions", "url", "http://127.0.0.1:9/hook"))).isTrue();
  }

  private double balance() throws Exception {
    return c.api("/api/user/account/get", "login", login).path("answer").path("Balance").asDouble();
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

  @Test
  void MT5后台删账号_查不到_原样放回() throws Exception {
    // crm-a-batch#3：同步基线 e2e 用——删掉后 user/logins、user/get 都查不到；放回后余额、组照旧；不认识的登录号跳过
    c.sim("/sim/admin/balance", "login", login, "amount", 12.5);
    JsonNode d = c.sim("/sim/admin/users/delete", "logins", java.util.List.of(login, 999_999_999L));
    assertThat(d.path("answer").path("deleted").toString()).isEqualTo("[" + login + "]");
    assertThat(c.api("/api/user/logins", "group", "*").path("answer").toString()).doesNotContain(String.valueOf(login));
    assertThat(c.api("/api/user/get", "login", login).path("retcode").asString()).startsWith("13 ");
    JsonNode r = c.sim("/sim/admin/users/undelete", "logins", java.util.List.of(login));
    assertThat(r.path("answer").path("restored").toString()).isEqualTo("[" + login + "]");
    JsonNode u = c.api("/api/user/get", "login", login).path("answer");
    assertThat(u.path("Group").asString()).isEqualTo("real\\standard");
    assertThat(c.api("/api/user/account/get", "login", login).path("answer").path("Balance").asDouble()).isEqualTo(12.5);
    assertThat(c.sim("/sim/admin/users/undelete", "logins", java.util.List.of(login)).path("answer").path("restored").toString()).as("放回一次就没了").isEqualTo("[]");
  }
}
