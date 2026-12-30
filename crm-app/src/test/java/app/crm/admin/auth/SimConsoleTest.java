package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.arch.TestRows;
import app.crm.customer.api.Customers;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;

/**
 * 后台"测试环境"页（crm-sim-console#1）：只给超管、每次操作记审计、参数不对 / 客户不存在 / 没有 MT5 账号 / 有几个账号 / 账号没有归属客户在 crm 这边就拒
 * （不发给模拟器）、保证金不够和模拟器没起照实显示、非超管 403。假 mt5-sim 用本机起的 HttpServer（记下收到的每个请求：方法、路径、正文），
 * 拒了的情况核对它一个请求都没收到。真 mt5-sim + 真 crm 的入金、造成交、佣金见 e2e/demo/demo-sim-console.spec.ts；生产不注册见 SimConsoleProdTest、ProductionGuardTest。
 */
@ExtendWith({TestRows.CleanupAfterClass.class, OutputCaptureExtension.class})
class SimConsoleTest extends ApprovalTestSupport {
  static final String URL = "/api/admin/sim-console";

  @Autowired
  SimConsoleClient client;
  @Autowired
  Customers customers;

  HttpServer server;
  /** 收到的请求："方法 路径 正文" */
  final List<String> requests = new CopyOnWriteArrayList<>();
  /** 路径 → {状态码, 正文}；没登记的按 200 默认回 */
  final Map<String, Object[]> replies = new ConcurrentHashMap<>();
  /** 造过的登录号：用例结束删掉（没有归属客户的那种不会跟着客户一起被清理） */
  final List<Long> logins = new CopyOnWriteArrayList<>();
  private int seq;

  @BeforeEach
  void fakeSim() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/sim/", ex -> {
      String path = ex.getRequestURI().getPath();
      String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      requests.add(ex.getRequestMethod() + " " + path + (body.isEmpty() ? "" : " " + body));
      Object[] r = replies.getOrDefault(path, defaults(path));
      byte[] b = ((String) r[1]).getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders((Integer) r[0], b.length);
      ex.getResponseBody().write(b);
      ex.close();
    });
    server.start();
    client.urlForTests("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stopSim() {
    for (long l : logins) jdbc.update("DELETE FROM mt_account WHERE login = ?", l);
    server.stop(0);
    client.urlForTests("http://127.0.0.1:1");
  }

  static Object[] defaults(String path) {
    return switch (path) {
      case "/sim/topup" -> new Object[] {200, """
          {"retcode":"0 Done","answer":{"running":true,"paused":false,"deposits":[{}],"payouts":[],
            "deliveries":[{"type":"deposit","eventId":"evt_AAA111","status":200}]}}"""};
      case "/sim/topup/deposit", "/sim/topup/replay" -> new Object[] {200,
          "{\"retcode\":\"0 Done\",\"answer\":{\"eventId\":\"evt_Q1w2E3r4T5y6U7i8\",\"type\":\"deposit\",\"status\":200,\"response\":\"{\\\"ok\\\":true}\"}}"};
      case "/sim/topup/pause" -> new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"paused\":true,\"was\":false}}"};
      case "/sim/demo/trade" -> new Object[] {200, """
          {"retcode":"0 Done","answer":{"login":8300001,"symbol":"EURUSD","closed":{"position":11,"dealIn":101,"dealOut":102,"lots":0.1,
            "priceOpen":1.1,"priceClose":1.1025,"profit":25.0},"open":{"position":12,"deal":103,"lots":0.1,"price":1.1025},"balance":1025.0}}"""};
      default -> path.startsWith("/sim/deals/") ? new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":102,\"Volume\":2000}}"}
          : new Object[] {404, "{}"};
    };
  }

  // —— 造数 ——

  long customer(String name, Long parentIb) {
    String email = "simc" + System.nanoTime() + "@example.test";
    return customers.create(new Customers.NewCustomer(email, email, "x", "TH", name, parentIb, null, "NATURAL", null, "127.0.0.1", LocalDateTime.of(2026, 12, 30, 1, 0)));
  }

  String no(long id) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
  }

  long account(Long customerId) {
    long login = 8_300_000L + (System.nanoTime() % 600_000L);
    while (count("SELECT COUNT(*) FROM mt_account WHERE login = ?", login) > 0) login++;
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (?,?,?,?,0,0,'ACTIVE',?)",
        login, customerId, "real\\standard", 100, LocalDateTime.now());
    logins.add(login);
    return login;
  }

  String allPermsRole() {
    String code = "simcon_all_" + (++seq) + "_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) SELECT ?, code FROM permission", roleId(code));
    return code;
  }

  long audits(String action, long staffId) {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = ? AND actor_type = 'STAFF' AND actor_id = ?", action, staffId);
  }

  JsonNode lastAuditExtra(long staffId) throws Exception {
    return JSON.readTree(jdbc.queryForObject("SELECT extra_json FROM audit_log WHERE action = '模拟器操作' AND actor_type = 'STAFF' AND actor_id = ? ORDER BY id DESC LIMIT 1",
        String.class, staffId));
  }

  JsonNode ok(String path, Who w, Map<String, ?> body) throws Exception {
    return body(post(URL + path, w, body).andExpect(status().isOk()));
  }

  /** 全部人的"模拟器操作"审计条数 */
  long allOps() {
    return count("SELECT COUNT(*) FROM audit_log WHERE action = '模拟器操作' AND actor_type = 'STAFF'");
  }

  /** 400，提示原文；拒了不发给模拟器、不记操作审计 */
  String bad(String path, Who w, Map<String, ?> body) throws Exception {
    int sent = requests.size();
    long ops0 = audits("模拟器操作", w.id());
    String msg = body(post(URL + path, w, body).andExpect(status().isBadRequest())).path("message").asString();
    assertThat(requests).as("参数不对不发给模拟器：" + path).hasSize(sent);
    assertThat(audits("模拟器操作", w.id())).as("参数不对不记操作审计：" + path).isEqualTo(ops0);
    return msg;
  }

  // —— 用例 ——

  @Test
  @DisplayName("主流程：超管菜单可见 → 模拟入金（客户号照抄带空格、小写也认）→ 模拟器收到规范化的客户号、金额、链；模拟一笔交易默认 0.1 手 +25 持仓 0.1，按客户号、按登录号都行，"
      + "有上级 IB 提示出佣金；每次操作一条审计（谁、参数、成功没有、结果第一行）；日志里没有参数")
  void 主流程(CapturedOutput out) throws Exception {
    Who sa = who("sa", "测试环境页超管");
    assertThat(getOk("/api/admin/me", sa).path("simConsole").asBoolean()).isTrue();
    long ib = customer("上级 IB", null);
    long c = customer("模拟客户", ib);
    String no = no(c);
    long login = account(c);

    String typed = (no.substring(0, 4) + " " + no.substring(4, 8) + " " + no.substring(8)).toLowerCase();
    JsonNode dep = ok("/deposit", sa, Map.of("customerNo", typed, "amount", "100"));
    assertThat(dep.path("ok").asBoolean()).isTrue();
    assertThat(dep.path("text").asString()).startsWith("✓ 已发到账回调，crm-app 收下了（100 USDT，TRC20）：刷新门户看钱包余额")
        .contains("事件号 evt_Q1w2E3r4T5y6U7i8");
    assertThat(dep.path("raw").asString()).contains("evt_Q1w2E3r4T5y6U7i8");
    assertThat(requests).singleElement().asString().startsWith("POST /sim/topup/deposit ");
    JsonNode sent = JSON.readTree(requests.get(0).substring("POST /sim/topup/deposit ".length()));
    assertThat(sent.path("customerId").asString()).isEqualTo(no);
    assertThat(sent.path("amount").asString()).isEqualTo("100");
    assertThat(sent.path("chain").asString()).isEqualTo("TRC20");
    JsonNode a1 = lastAuditExtra(sa.id());
    assertThat(a1.path("simOp").asString()).isEqualTo("模拟入金");
    assertThat(a1.path("simParams").asString()).isEqualTo("客户 " + no + "，100 USDT，TRC20");
    assertThat(a1.path("simOk").asBoolean()).isTrue();
    assertThat(a1.path("simReply").asString()).startsWith("✓ 已发到账回调");

    requests.clear();
    JsonNode tr = ok("/trade", sa, Map.of("target", no));
    assertThat(tr.path("ok").asBoolean()).isTrue();
    assertThat(tr.path("text").asString()).startsWith("✓ 已在 MT5 模拟器里给客户 " + no + "（MT5 登录号 8300001）造好成交：")
        .contains("已平仓：EURUSD 买 0.1 手，开 1.10000 → 平 1.10250，盈亏 +25.00（成交号 101、102）")
        .contains("持仓：EURUSD 买 0.1 手 @ 1.10250（持仓号 12）").contains("MT5 余额：1025.00").contains("这个客户有上级 IB").contains("按成交号 102 查");
    JsonNode t = JSON.readTree(requests.get(0).substring("POST /sim/demo/trade ".length()));
    assertThat(requests.get(0)).startsWith("POST /sim/demo/trade ");
    assertThat(t.path("login").asString()).isEqualTo(String.valueOf(login));
    assertThat(t.path("symbol").asString()).isEqualTo("EURUSD");
    assertThat(t.path("lots").asString()).isEqualTo("0.10");
    assertThat(t.path("profit").asString()).isEqualTo("25.00");
    assertThat(t.path("holdLots").asString()).isEqualTo("0.10");
    assertThat(lastAuditExtra(sa.id()).path("simParams").asString()).isEqualTo("客户 " + no + "，EURUSD 0.10 手，盈亏 25.00，持仓 0.10 手");

    // 按登录号；没有上级 IB 的客户
    long c2 = customer("没有上级", null);
    long login2 = account(c2);
    requests.clear();
    JsonNode tr2 = ok("/trade", sa, Map.of("target", String.valueOf(login2), "symbol", "XAUUSD", "lots", "1", "profit", "-12.5", "holdLots", "0"));
    assertThat(tr2.path("text").asString()).contains("这个客户没有上级 IB：不产生佣金。").contains("客户 " + no(c2));
    JsonNode t2 = JSON.readTree(requests.get(0).substring("POST /sim/demo/trade ".length()));
    assertThat(t2.path("login").asString()).isEqualTo(String.valueOf(login2));
    assertThat(t2.path("lots").asString()).isEqualTo("1");
    assertThat(t2.path("profit").asString()).isEqualTo("-12.5");
    assertThat(t2.path("holdLots").asString()).isEqualTo("0");
    assertThat(audits("模拟器操作", sa.id())).isEqualTo(3);
    assertThat(out.getAll()).doesNotContain(no).doesNotContain(String.valueOf(login2));
  }

  @Test
  @DisplayName("其余几项：状态、回调重放（原样 / 换金额）、TopUP 暂停 / 恢复、改成交手数（volume = 手数 × 10000）；模拟器回的错照实显示")
  void 其余几项() throws Exception {
    Who sa = who("sa", "测试环境页超管其余");
    JsonNode st = getOk(URL, sa);
    assertThat(st.path("available").asBoolean()).isTrue();
    assertThat(st.path("running").asBoolean()).isTrue();
    assertThat(st.path("text").asString()).startsWith("TopUP 模拟器：在跑").contains("到账 1 笔、打款 0 笔").contains("deposit evt_AAA111 → crm-app 回 200");
    // crm-sim-console#2（#260 审查 🟡3）：GET 状态只读，不记操作审计；raw 只有白名单字段（🟡4）
    assertThat(audits("模拟器操作", sa.id())).as("GET 状态不记操作审计").isZero();
    assertThat(JSON.readTree(st.path("raw").asString())).isEqualTo(JSON.readTree("""
        {"running":true,"paused":false,"deposits":1,"payouts":0,"deliveries":[{"type":"deposit","eventId":"evt_AAA111","status":200}]}"""));

    requests.clear();
    assertThat(ok("/replay", sa, Map.of("eventId", "evt_AAA111")).path("text").asString()).startsWith("已把到账回调 evt_AAA111 原样再发一次").contains("✓ crm-app 收下了（HTTP 200）");
    assertThat(requests).containsExactly("POST /sim/topup/replay {\"eventId\":\"evt_AAA111\"}");
    requests.clear();
    assertThat(ok("/replay", sa, Map.of("eventId", "evt_AAA111", "amount", "20")).path("text").asString()).startsWith("已把到账回调 evt_AAA111 换成金额 20 USDT 再发一次");
    assertThat(requests).containsExactly("POST /sim/topup/replay {\"eventId\":\"evt_AAA111\",\"amount\":\"20\"}");

    requests.clear();
    assertThat(ok("/pause", sa, Map.of("paused", true)).path("text").asString()).startsWith("✓ TopUP 模拟器已暂停服务");
    assertThat(ok("/pause", sa, Map.of("paused", false)).path("text").asString()).isEqualTo("✓ TopUP 模拟器已恢复服务");
    assertThat(requests).containsExactly("POST /sim/topup/pause {\"paused\":true}", "POST /sim/topup/pause {\"paused\":false}");
    assertThat(lastAuditExtra(sa.id()).path("simOp").asString()).isEqualTo("TopUP 恢复");

    requests.clear();
    JsonNode dl = ok("/deal-lots", sa, Map.of("deal", "102", "lots", "0.2"));
    assertThat(dl.path("ok").asBoolean()).isTrue();
    assertThat(dl.path("text").asString()).startsWith("✓ 已把模拟器里成交 102 的手数改成 0.2");
    assertThat(requests).containsExactly("PATCH /sim/deals/102 {\"volume\":2000}");
    // 模拟器里没有这笔成交：控制接口回 200 + 错误码（ExceptionHandler）→ 照实显示没改
    replies.put("/sim/deals/999", new Object[] {200, "{\"retcode\":\"13 Not found\",\"message\":\"deal 不存在\"}"});
    JsonNode nf = ok("/deal-lots", sa, Map.of("deal", "999", "lots", "0.2"));
    assertThat(nf.path("ok").asBoolean()).isFalse();
    assertThat(nf.path("text").asString()).isEqualTo("✗ 没改（模拟器回 200 13 Not found）：deal 不存在");
    assertThat(lastAuditExtra(sa.id()).path("simOk").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("参数不对：400，提示原文和 deploy/crm 一致；一个请求都没发给模拟器、不记操作审计")
  void 参数不对() throws Exception {
    Who sa = who("sa", "测试环境页超管参数");
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C12", "amount", "1"))).isEqualTo(SimConsoleController.MSG_DEPOSIT_NO);
    assertThat(bad("/deposit", sa, Map.of("amount", "1"))).isEqualTo(SimConsoleController.MSG_DEPOSIT_NO);
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "-5"))).isEqualTo(SimConsoleController.MSG_AMOUNT);
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "1.1234567"))).isEqualTo(SimConsoleController.MSG_AMOUNT);
    // crm-sim-console#2（#260 审查 🟡1）：0 也拒，和回调重放、deploy/crm 一致
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "0"))).isEqualTo(SimConsoleController.MSG_AMOUNT);
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "0.000000"))).isEqualTo(SimConsoleController.MSG_AMOUNT);
    assertThat(bad("/deposit", sa, Map.of("customerNo", "C8M3QZ7KD2X6", "amount", "10", "chain", "BTC"))).isEqualTo(SimConsoleController.MSG_CHAIN);
    assertThat(bad("/replay", sa, Map.of("eventId", "evt_a-b"))).startsWith(SimConsoleController.MSG_EVENT);
    assertThat(bad("/replay", sa, Map.of("eventId", "evt_abc", "amount", "0"))).endsWith(SimConsoleController.MSG_REPLAY_AMOUNT);
    assertThat(bad("/pause", sa, Map.of("paused", "yes"))).isEqualTo(SimConsoleController.MSG_PAUSED);
    assertThat(bad("/pause", sa, Map.of())).isEqualTo(SimConsoleController.MSG_PAUSED);
    assertThat(bad("/trade", sa, Map.of())).isEqualTo(SimConsoleController.MSG_TARGET);
    assertThat(bad("/trade", sa, Map.of("target", "abc"))).isEqualTo(SimConsoleController.MSG_TARGET);
    assertThat(bad("/trade", sa, Map.of("target", "0123"))).isEqualTo(SimConsoleController.MSG_TARGET);
    assertThat(bad("/trade", sa, Map.of("target", "100001", "symbol", "EUR/USD"))).isEqualTo(SimConsoleController.MSG_SYMBOL);
    for (String lots : List.of("0", "0.00", "100.01", "0.001", "abc", "1000")) {
      assertThat(bad("/trade", sa, Map.of("target", "100001", "lots", lots))).as(lots).isEqualTo(SimConsoleController.MSG_LOTS);
    }
    assertThat(bad("/trade", sa, Map.of("target", "100001", "holdLots", "-1"))).isEqualTo(SimConsoleController.MSG_HOLD);
    assertThat(bad("/trade", sa, Map.of("target", "100001", "holdLots", "101"))).isEqualTo(SimConsoleController.MSG_HOLD);
    assertThat(bad("/trade", sa, Map.of("target", "100001", "profit", "1000000.01"))).isEqualTo(SimConsoleController.MSG_PROFIT);
    assertThat(bad("/trade", sa, Map.of("target", "100001", "profit", "1.234"))).isEqualTo(SimConsoleController.MSG_PROFIT);
    assertThat(bad("/deal-lots", sa, Map.of("deal", "0", "lots", "1"))).isEqualTo(SimConsoleController.MSG_DEAL);
    assertThat(bad("/deal-lots", sa, Map.of("deal", "5", "lots", "0"))).isEqualTo(SimConsoleController.MSG_DEAL_LOTS);
    // 没正文（JSON null）
    long ops0 = audits("模拟器操作", sa.id());
    assertThat(postJson(URL + "/deposit", OFFICE_IP, null, sa.c()).andReturn().getResponse().getStatus()).isEqualTo(400);
    assertThat(audits("模拟器操作", sa.id())).isEqualTo(ops0).isZero();
    assertThat(requests).isEmpty();
  }

  @Test
  @DisplayName("crm 这边就拒：没有客户、客户没有 MT5 账号、有 2 个账号、没有这个登录号、账号没有归属客户 → 提示原文同 deploy/crm，模拟器一个请求都没收到；记审计（不成功）")
  void crm这边拒() throws Exception {
    Who sa = who("sa", "测试环境页超管拒绝");
    long noAcc = customer("没有账号", null);
    long two = customer("两个账号", null);
    long l1 = account(two);
    long l2 = account(two);
    long orphan = account(null);
    String ghost = "C0000000000" + "0";

    JsonNode r = ok("/deposit", sa, Map.of("customerNo", ghost, "amount", "100"));
    assertThat(r.path("ok").asBoolean()).isFalse();
    assertThat(r.path("text").asString()).isEqualTo("✗ 没有客户 " + ghost + "（客户号在门户右上角、后台客户列表里）");
    assertThat(ok("/trade", sa, Map.of("target", ghost)).path("text").asString()).isEqualTo("✗ 没有客户 " + ghost + "（客户号在门户右上角、后台客户列表里）");
    assertThat(ok("/trade", sa, Map.of("target", no(noAcc))).path("text").asString())
        .isEqualTo("✗ 客户 " + no(noAcc) + " 还没有 MT5 账号：先在门户\"账户\"页开一个（或后台代开），再造成交");
    assertThat(ok("/trade", sa, Map.of("target", no(two))).path("text").asString())
        .isEqualTo("✗ 客户 " + no(two) + " 有 2 个 MT5 账号，用登录号指定是哪一个：" + Math.min(l1, l2) + " " + Math.max(l1, l2));
    assertThat(ok("/trade", sa, Map.of("target", "9999999999999999999")).path("text").asString()).startsWith("✗ crm 里没有 MT5 登录号 9999999999999999999");
    assertThat(ok("/trade", sa, Map.of("target", "7999999")).path("text").asString()).isEqualTo("✗ crm 里没有 MT5 登录号 7999999（门户\"账户\"页、后台客户详情里能看到登录号）");
    assertThat(ok("/trade", sa, Map.of("target", String.valueOf(orphan))).path("text").asString())
        .isEqualTo("✗ MT5 账号 " + orphan + " 在 crm 里没有归属客户（对不上的账号），不造成交");
    // 有 2 个账号的按登录号指定就行
    assertThat(ok("/trade", sa, Map.of("target", String.valueOf(l2))).path("ok").asBoolean()).isTrue();
    assertThat(requests).hasSize(1);
    assertThat(audits("模拟器操作", sa.id())).isEqualTo(8);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = '模拟器操作' AND actor_type = 'STAFF' AND actor_id = ? AND JSON_EXTRACT(extra_json, '$.simOk') = false", sa.id())).isEqualTo(7);
  }

  @Test
  @DisplayName("模拟器拒：保证金不够（409）、TopUP 模拟器没起（409）、品种没有（400）→ 照实显示模拟器的话，不当成功")
  void 模拟器拒() throws Exception {
    Who sa = who("sa", "测试环境页超管模拟器拒");
    long c = customer("保证金不够", null);
    account(c);
    replies.put("/sim/demo/trade", new Object[] {409, "{\"retcode\":\"10019 No money\",\"message\":\"保证金不够开 50.0 手（可用保证金 100.0），先入金或把手数调小\"}"});
    JsonNode r = ok("/trade", sa, Map.of("target", no(c), "lots", "50"));
    assertThat(r.path("ok").asBoolean()).isFalse();
    assertThat(r.path("simStatus").asInt()).isEqualTo(409);
    assertThat(r.path("text").asString()).isEqualTo("✗ 没有造（模拟器回 409）：保证金不够开 50.0 手（可用保证金 100.0），先入金或把手数调小");
    replies.put("/sim/topup/deposit", new Object[] {409, "{\"retcode\":\"409 not running\",\"message\":\"TopUP 模拟器没启动（没配端口或 Key / 签名密钥）\"}"});
    assertThat(ok("/deposit", sa, Map.of("customerNo", no(c), "amount", "10")).path("text").asString()).isEqualTo("✗ 模拟器没发（409）：TopUP 模拟器没启动（没配端口或 Key / 签名密钥）");
    // crm-app 没收下（例如客户没取过地址时模拟器 400；取过但 crm-app 回非 200）
    replies.put("/sim/topup/deposit", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"eventId\":\"evt_X1\",\"status\":409,\"response\":\"重复\"}}"});
    JsonNode d = ok("/deposit", sa, Map.of("customerNo", no(c), "amount", "10"));
    assertThat(d.path("ok").asBoolean()).isFalse();
    assertThat(d.path("text").asString()).startsWith("✗ 已发到账回调，crm-app 回 409：重复");
    assertThat(lastAuditExtra(sa.id()).path("simOk").asBoolean()).isFalse();
  }

  @Test
  @DisplayName("模拟器没起（连不上）：六个操作都 200 ok=false + \"连不上 MT5 模拟器\"，不报 500；状态 available=false")
  void 模拟器没起() throws Exception {
    Who sa = who("sa", "测试环境页超管连不上");
    long c = customer("连不上", null);
    account(c);
    client.urlForTests("http://127.0.0.1:1");
    JsonNode st = getOk(URL, sa);
    assertThat(st.path("available").asBoolean()).isFalse();
    assertThat(st.path("text").asString()).isEqualTo(SimConsoleController.SIM_DOWN);
    for (Object[] op : new Object[][] {{"/deposit", Map.of("customerNo", no(c), "amount", "10")}, {"/replay", Map.of("eventId", "evt_A")},
        {"/pause", Map.of("paused", true)}, {"/trade", Map.of("target", no(c))}, {"/deal-lots", Map.of("deal", "5", "lots", "1")}}) {
      @SuppressWarnings("unchecked")
      JsonNode r = ok((String) op[0], sa, (Map<String, ?>) op[1]);
      assertThat(r.path("ok").asBoolean()).as((String) op[0]).isFalse();
      assertThat(r.path("text").asString()).as((String) op[0]).isEqualTo(SimConsoleController.SIM_DOWN);
    }
    // 五个写操作各一条；状态（GET）不记（crm-sim-console#2）
    assertThat(audits("模拟器操作", sa.id())).isEqualTo(5);
  }

  @Test
  @DisplayName("非超管哪怕有全部权限点也 403（每次记一条越权访问），me.simConsole 为假；没登录 401；模拟器一个请求都没收到、没记操作审计")
  void 非超管403() throws Exception {
    Who all = who(allPermsRole(), "全部权限点的非超管");
    Who cs = who("cs", "客服点测试环境页");
    long c = customer("非超管目标", null);
    account(c);
    Map<String, Map<String, ?>> posts = Map.of("/deposit", Map.of("customerNo", no(c), "amount", "10"), "/replay", Map.of("eventId", "evt_A"),
        "/pause", Map.of("paused", true), "/trade", Map.of("target", no(c)), "/deal-lots", Map.of("deal", "5", "lots", "1"));
    for (Who w : List.of(all, cs)) {
      assertThat(getOk("/api/admin/me", w).path("simConsole").asBoolean()).isFalse();
      long ops0 = audits("模拟器操作", w.id());
      long star0 = audits("越权访问", w.id());
      getAs(URL, OFFICE_IP, w.c()).andExpect(status().isForbidden());
      for (var e : posts.entrySet()) {
        post(URL + e.getKey(), w, e.getValue()).andExpect(status().isForbidden());
        assertThat(requests).as(e.getKey()).isEmpty();
      }
      assertThat(audits("模拟器操作", w.id())).isEqualTo(ops0).isZero();
      assertThat(audits("越权访问", w.id())).isEqualTo(star0 + 6);
    }
    long all0 = allOps();
    getAs(URL, OFFICE_IP).andExpect(status().isUnauthorized());
    postJson(URL + "/trade", OFFICE_IP, Map.of("target", no(c))).andExpect(status().isUnauthorized());
    assertThat(allOps()).isEqualTo(all0);
    assertThat(requests).isEmpty();
  }

  @Test
  @DisplayName("原始回复只给白名单字段（crm-sim-console#2，#260 审查 🟡4）：模拟器多回的字段（地址、客户、密钥样的）一个都不给前端；回调响应体截 300 字；模拟器回错只给 retcode、message")
  void 原始回复白名单() throws Exception {
    Who sa = who("sa", "测试环境页超管白名单");
    long c = customer("白名单", null);
    account(c);
    String leak = "LEAK_9f3a";
    replies.put("/sim/topup", new Object[] {200, """
        {"retcode":"0 Done","x":"%1$s","answer":{"running":true,"paused":true,"customers":{"C1":{"address":"%1$s"}},"deposits":[{"address":"%1$s"},{}],
          "payouts":[{"to":"%1$s"}],"deliveries":[%2$s{"type":"deposit","eventId":"evt_LAST","status":409,"response":"%1$s","body":"%1$s"}]}}"""
        .formatted(leak, "{\"type\":\"deposit\",\"eventId\":\"evt_OLD\",\"status\":200},".repeat(5))});
    JsonNode st = JSON.readTree(getOk(URL, sa).path("raw").asString());
    assertThat(st.toString()).doesNotContain(leak).doesNotContain("customers").doesNotContain("address");
    assertThat(st.toString().split("evt_OLD", -1)).as("6 条回调只给最近 5 条").hasSize(5);
    assertThat(st.path("paused").asBoolean()).isTrue();
    assertThat(st.path("deposits").asInt()).isEqualTo(2);
    assertThat(st.path("payouts").asInt()).isEqualTo(1);
    assertThat(st.path("deliveries")).hasSize(5);
    assertThat(st.path("deliveries").get(4)).isEqualTo(JSON.readTree("{\"type\":\"deposit\",\"eventId\":\"evt_LAST\",\"status\":409}"));

    String longRes = "R".repeat(400);
    replies.put("/sim/topup/deposit", new Object[] {200, """
        {"retcode":"0 Done","answer":{"eventId":"evt_W1","type":"deposit","status":200,"response":"%s","address":"%s","signature":"%s"}}""".formatted(longRes, leak, leak)});
    JsonNode dep = JSON.readTree(ok("/deposit", sa, Map.of("customerNo", no(c), "amount", "10")).path("raw").asString());
    assertThat(dep.toString()).doesNotContain(leak);
    assertThat(dep.path("answer").path("eventId").asString()).isEqualTo("evt_W1");
    assertThat(dep.path("answer").path("status").asInt()).isEqualTo(200);
    assertThat(dep.path("answer").path("response").asString()).hasSizeLessThanOrEqualTo(301).startsWith("RRR");
    assertThat(dep.path("answer").has("type")).isFalse();
    replies.put("/sim/topup/replay", replies.get("/sim/topup/deposit"));
    assertThat(ok("/replay", sa, Map.of("eventId", "evt_W1")).path("raw").asString()).doesNotContain(leak).contains("evt_W1");
    // 白名单里的字段要是变成了对象 / 数组（模拟器改了格式），整个跳过，不把里面的东西带出去
    replies.put("/sim/topup/replay", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"eventId\":{\"k\":\"%1$s\"},\"status\":[\"%1$s\"]}}".formatted(leak)});
    assertThat(JSON.readTree(ok("/replay", sa, Map.of("eventId", "evt_W1")).path("raw").asString())).isEqualTo(JSON.readTree("{\"retcode\":\"0 Done\"}"));

    replies.put("/sim/topup/pause", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"paused\":true,\"was\":false,\"k\":\"%s\"}}".formatted(leak)});
    assertThat(JSON.readTree(ok("/pause", sa, Map.of("paused", true)).path("raw").asString()))
        .isEqualTo(JSON.readTree("{\"retcode\":\"0 Done\",\"answer\":{\"paused\":true,\"was\":false}}"));

    replies.put("/sim/demo/trade", new Object[] {200, """
        {"retcode":"0 Done","answer":{"login":8300001,"symbol":"EURUSD","password":"%1$s","closed":{"position":11,"dealIn":101,"dealOut":102,"lots":0.1,
          "priceOpen":1.1,"priceClose":1.1025,"profit":25.0,"comment":"%1$s"},"open":{"position":12,"deal":103,"lots":0.1,"price":1.1025,"x":"%1$s"},"balance":1025.0,"group":"%1$s"}}"""
        .formatted(leak)});
    JsonNode tr = JSON.readTree(ok("/trade", sa, Map.of("target", no(c))).path("raw").asString());
    assertThat(tr.toString()).doesNotContain(leak);
    assertThat(tr.path("answer").path("open").path("deal").asLong()).as("e2e 从这里取持仓成交号").isEqualTo(103);
    assertThat(tr.path("answer").path("closed").path("dealOut").asLong()).isEqualTo(102);
    assertThat(tr.path("answer").path("balance").asDouble()).isEqualTo(1025.0);

    replies.put("/sim/deals/102", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":102,\"Volume\":2000,\"Comment\":\"%s\"}}".formatted(leak)});
    JsonNode dl = JSON.readTree(ok("/deal-lots", sa, Map.of("deal", "102", "lots", "0.2")).path("raw").asString());
    assertThat(dl).isEqualTo(JSON.readTree("{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":102,\"Volume\":2000}}"));

    replies.put("/sim/demo/trade", new Object[] {409, "{\"retcode\":\"10019 No money\",\"message\":\"保证金不够\",\"trace\":\"%s\"}".formatted(leak)});
    assertThat(JSON.readTree(ok("/trade", sa, Map.of("target", no(c))).path("raw").asString()))
        .isEqualTo(JSON.readTree("{\"retcode\":\"10019 No money\",\"message\":\"保证金不够\"}"));
  }

  @Test
  @DisplayName("查看某笔成交（crm-sim-console#2）：GET 只读查模拟器 /sim/deals/{deal}，结果一行（类型、登录号、品种、手数、盈亏、时间），raw 白名单；成交号不对 400 同改手数、不发；"
      + "查不到 / 模拟器没起照实显示；不记操作审计；非超管 403 记越权访问")
  void 查看某笔成交() throws Exception {
    Who sa = who("sa", "测试环境页超管查成交");
    String leak = "LEAK_7c1d";
    replies.put("/sim/deals/103", new Object[] {200, """
        {"retcode":"0 Done","answer":{"Deal":103,"Login":8300001,"Order":9,"PositionID":12,"Action":1,"Entry":1,"Symbol":"XAUUSD","Volume":2500,"VolumeClosed":0,
          "Price":2400.5,"Profit":-12.5,"Commission":0,"Storage":0,"Comment":"%s","Time":1798588800,"TimeMsc":1798588800000}}""".formatted(leak)});
    JsonNode v = getOk(URL + "/deals/103", sa);
    assertThat(v.path("ok").asBoolean()).isTrue();
    assertThat(v.path("text").asString()).isEqualTo("成交 103：MT5 登录号 8300001，XAUUSD 卖，平仓 0.25 手，盈亏 -12.50，时间 2026-12-29 22:00:00（UTC），服务器时间 2026-12-30 00:00:00");
    assertThat(JSON.readTree(v.path("raw").asString())).isEqualTo(JSON.readTree("""
        {"retcode":"0 Done","answer":{"Deal":103,"Action":1,"Entry":1,"Login":8300001,"Symbol":"XAUUSD","Volume":2500,"Profit":-12.5,"Time":1798588800}}"""));
    assertThat(requests).containsExactly("GET /sim/deals/103");
    replies.put("/sim/deals/104", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":104,\"Login\":8300001,\"Action\":0,\"Entry\":0,\"Symbol\":\"EURUSD\",\"Volume\":1000,\"Profit\":0,\"Time\":0}}"});
    assertThat(getOk(URL + "/deals/104", sa).path("text").asString()).isEqualTo("成交 104：MT5 登录号 8300001，EURUSD 买，开仓 0.1 手，盈亏 +0.00，时间 —");

    // crm-regression-fix-b 🟡18：余额类成交按类型写金额（不写"开仓 0 手"）；时间按服务器时间换算（冬令时 GMT+2、夏令时 GMT+3），和佣金明细同一口径
    replies.put("/sim/deals/105", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":105,\"Login\":8300001,\"Action\":2,\"Entry\":0,\"Symbol\":\"\",\"Volume\":0,\"Profit\":500,\"Time\":1782907200}}"});
    assertThat(getOk(URL + "/deals/105", sa).path("text").asString()).isEqualTo("成交 105：MT5 登录号 8300001，余额操作 +500.00，时间 2026-07-01 09:00:00（UTC），服务器时间 2026-07-01 12:00:00");
    replies.put("/sim/deals/106", new Object[] {200, "{\"retcode\":\"0 Done\",\"answer\":{\"Deal\":106,\"Login\":8300001,\"Action\":2,\"Profit\":-20.5,\"Time\":1798588800}}"});
    assertThat(getOk(URL + "/deals/106", sa).path("text").asString()).isEqualTo("成交 106：MT5 登录号 8300001，余额操作 -20.50，时间 2026-12-29 22:00:00（UTC），服务器时间 2026-12-30 00:00:00");

    // 模拟器里没有：控制接口回 200 + 13 Not found
    replies.put("/sim/deals/999", new Object[] {200, "{\"retcode\":\"13 Not found\",\"message\":\"deal 不存在\",\"x\":\"%s\"}".formatted(leak)});
    JsonNode nf = getOk(URL + "/deals/999", sa);
    assertThat(nf.path("ok").asBoolean()).isFalse();
    assertThat(nf.path("text").asString()).isEqualTo("✗ 查不到（模拟器回 200 13 Not found）：deal 不存在");
    assertThat(nf.path("raw").asString()).doesNotContain(leak);

    // 成交号不对：400 同改手数，不发
    requests.clear();
    for (String bad : List.of("0", "abc", "1234567890123456789", "-5")) {
      assertThat(body(getAs(URL + "/deals/" + bad, OFFICE_IP, sa.c()).andExpect(status().isBadRequest())).path("message").asString()).as(bad)
          .isEqualTo(SimConsoleController.MSG_DEAL);
    }
    assertThat(requests).isEmpty();

    // 模拟器没起
    client.urlForTests("http://127.0.0.1:1");
    JsonNode down = getOk(URL + "/deals/103", sa);
    assertThat(down.path("ok").asBoolean()).isFalse();
    assertThat(down.path("text").asString()).isEqualTo(SimConsoleController.SIM_DOWN);
    assertThat(audits("模拟器操作", sa.id())).as("GET 不记操作审计").isZero();

    // 非超管：403、记越权访问、不发
    Who cs = who("cs", "客服查成交");
    long star0 = audits("越权访问", cs.id());
    getAs(URL + "/deals/103", OFFICE_IP, cs.c()).andExpect(status().isForbidden());
    assertThat(audits("越权访问", cs.id())).isEqualTo(star0 + 1);
    assertThat(audits("模拟器操作", cs.id())).isZero();
    assertThat(requests).isEmpty();
  }

  @Test
  @DisplayName("两边说法一致：页面的参数提示、crm 这边拒的提示，原文都在 deploy/crm（topup-sim、demo-trade）或 mt5-sim 里")
  void 两边说法一致() throws Exception {
    String crm = Files.readString(Path.of("../deploy/crm")).replace("\\\"", "\"");
    for (String m : List.of(SimConsoleController.MSG_TARGET, SimConsoleController.MSG_SYMBOL, SimConsoleController.MSG_LOTS, SimConsoleController.MSG_HOLD,
        SimConsoleController.MSG_PROFIT, SimConsoleController.MSG_DEPOSIT_NO, SimConsoleController.MSG_AMOUNT, SimConsoleController.MSG_EVENT,
        SimConsoleController.MSG_REPLAY_AMOUNT)) {
      assertThat(crm).as(m).contains(m);
    }
    for (String f : List.of(SimConsoleController.NO_LOGIN, SimConsoleController.NO_CUSTOMER, SimConsoleController.NO_ACCOUNT, SimConsoleController.MANY_ACCOUNTS,
        SimConsoleController.NO_OWNER)) {
      for (String part : f.split("%[sd]")) assertThat(crm).as(f).contains(part);
    }
    String sim = Files.readString(Path.of("../mt5-sim/src/main/java/app/crm/mt5sim/TopUpSim.java")) + Files.readString(Path.of("../mt5-sim/src/main/java/app/crm/mt5sim/TopUpSimController.java"));
    assertThat(sim).contains(SimConsoleController.MSG_CHAIN).contains(SimConsoleController.MSG_PAUSED);
  }
}
