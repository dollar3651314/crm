package app.crm.tradeacct;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 假 mt-gateway（本机 HttpServer，真 HTTP）：<b>不光模拟"回什么"，也核对"收到什么"</b>（案例《假替身不查参数，真接口全被拒》）。
 * 每条命令的参数名照 mt5-sim 的 {@code WebApiController} 读的那几个（真实 MT5 Web API 同名）：多了不认识的参数、少了必填的、
 * 密码不合模拟器的策略（≥ 8 位、有字母和数字）、改密码的 type 不是 main / investor，一律像模拟器那样回参数错（retcode 3：
 * 资金类命令网关判 REFUSED，查询类判 FAILED），并记进 {@link #badParams}——用例结尾断言它是空的。
 */
final class FakeGateway {
  /** 命令 → 模拟器认的参数名 */
  static final Map<String, Set<String>> ALLOWED = Map.of(
      "user/add", Set.of("login", "group", "leverage", "name", "email", "pass_main", "pass_investor", "comment"),
      "user/get", Set.of("login"),
      "user/update", Set.of("login", "group", "leverage", "name", "comment"),
      "user/change_password", Set.of("login", "type", "password"),
      "user/account/get", Set.of("login"),
      "position/get_total", Set.of("login"));
  /** 命令 → 必填参数（模拟器缺了就报参数错） */
  static final Map<String, Set<String>> REQUIRED = Map.of(
      "user/add", Set.of("group", "leverage", "pass_main", "pass_investor"),
      "user/get", Set.of("login"),
      "user/update", Set.of("login"),
      "user/change_password", Set.of("login", "type", "password"),
      "user/account/get", Set.of("login"),
      "position/get_total", Set.of("login"));
  static final Set<String> FUND = Set.of("trade/balance", "user/add", "user/update");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  final HttpServer server;
  final String token;
  /** user/add 怎么答：DONE / REFUSED / UNKNOWN */
  final AtomicReference<String> addMode = new AtomicReference<>("DONE");
  /** user/update 怎么答：DONE / REFUSED / UNKNOWN */
  final AtomicReference<String> updateMode = new AtomicReference<>("DONE");
  /** user/update 按顺序先答这些（用完再按 {@link #updateMode}）：R-15-06 第一次超时、重发成功这类用例用 */
  final java.util.Queue<String> updateQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
  /** 设了就让 user/update 在回答前等它放开（最多 30 秒）：模拟"MT5 正在改"那一段；进来一次 {@link #updateEntered} 加 1（不靠睡） */
  final AtomicReference<java.util.concurrent.CountDownLatch> updateHold = new AtomicReference<>();
  final java.util.concurrent.Semaphore updateEntered = new java.util.concurrent.Semaphore(0);
  /** user/change_password 怎么答：DONE / REJECTED（参数错 3）/ UNKNOWN */
  final AtomicReference<String> passwordMode = new AtomicReference<>("DONE");
  /** user/get 查不查得到 */
  final AtomicBoolean exists = new AtomicBoolean(false);
  /** user/get 回的杠杆 */
  final AtomicInteger leverage = new AtomicInteger(0);
  /** {@code /internal/status} 回的 connected（MT5 连没连上，AC-03-06） */
  final AtomicBoolean connected = new AtomicBoolean(true);
  /** user/account/get 回的净值、position/get_total 回的持仓数 */
  final AtomicReference<String> equity = new AtomicReference<>("0.00");
  /** user/account/get 回的 Balance；null = 不回这个字段（crm-regression-fix-b#1 第 6 项） */
  final AtomicReference<String> balance = new AtomicReference<>(null);
  final AtomicInteger positions = new AtomicInteger(0);
  /** 收到的每次调用：命令 + 参数 */
  final List<Map<String, Object>> calls = new CopyOnWriteArrayList<>();
  /** 参数不对的调用（应该一直是空的） */
  final List<String> badParams = new CopyOnWriteArrayList<>();

  private FakeGateway(String token) {
    this.token = token;
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8));
    server.createContext("/internal/mt5/call", this::handle);
    server.createContext("/internal/status", this::status);
    server.start();
  }

  static FakeGateway start(String token) {
    return new FakeGateway(token);
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void reset() {
    addMode.set("DONE");
    updateMode.set("DONE");
    updateQueue.clear();
    updateHold.set(null);
    updateEntered.drainPermits();
    passwordMode.set("DONE");
    exists.set(false);
    leverage.set(0);
    connected.set(true);
    equity.set("0.00");
    balance.set(null);
    positions.set(0);
    calls.clear();
    badParams.clear();
  }

  /** 某条命令收到的参数（按先后） */
  List<Map<String, Object>> params(String command) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> c : calls) if (command.equals(c.get("command"))) out.add(Collections.unmodifiableMap(asMap(c.get("params"))));
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object o) {
    return (Map<String, Object>) o;
  }

  private void status(HttpExchange ex) throws IOException {
    try (ex) {
      if (!token.equals(ex.getRequestHeaders().getFirst("X-Gateway-Token"))) {
        ex.sendResponseHeaders(401, -1);
        return;
      }
      byte[] b = ("{\"connected\":" + connected.get() + ",\"lastHandshake\":\"\"}").getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
    }
  }

  private void handle(HttpExchange ex) throws IOException {
    try (ex) {
      if (!token.equals(ex.getRequestHeaders().getFirst("X-Gateway-Token"))) {
        ex.sendResponseHeaders(401, -1);
        return;
      }
      JsonNode body = JSON.readTree(new String(ex.getRequestBody().readNBytes(1 << 20), StandardCharsets.UTF_8));
      String command = body.path("command").asString("");
      Map<String, Object> params = new LinkedHashMap<>();
      body.path("params").properties().forEach(e -> params.put(e.getKey(), e.getValue().isNumber() ? e.getValue().asLong() : e.getValue().asString()));
      Map<String, Object> call = new LinkedHashMap<>();
      call.put("command", command);
      call.put("params", params);
      calls.add(call);
      java.util.concurrent.CountDownLatch hold = "user/update".equals(command) ? updateHold.get() : null;
      if (hold != null) {
        updateEntered.release();
        try {
          hold.await(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      String problem = problem(command, params);
      String out;
      if (problem != null) {
        badParams.add(command + "：" + problem);
        out = result(FUND.contains(command) ? "REFUSED" : "FAILED", "3 Invalid parameters", "{}");
      } else {
        out = switch (command) {
          case "user/add" -> switch (addMode.get()) {
            case "REFUSED" -> result("REFUSED", "3", "{}");
            case "UNKNOWN" -> result("UNKNOWN", "", "{}");
            default -> result("DONE", "0", "{\"Login\":" + params.get("login") + "}");
          };
          case "user/update" -> switch (java.util.Objects.requireNonNullElseGet(updateQueue.poll(), updateMode::get)) {
            case "REFUSED" -> result("REFUSED", "3", "{}");
            case "UNKNOWN" -> result("UNKNOWN", "", "{}");
            default -> result("DONE", "0", "{\"Login\":" + params.get("login") + ",\"Leverage\":" + params.get("leverage") + "}");
          };
          case "user/get" -> exists.get() || leverage.get() > 0
              ? result("DONE", "0", "{\"Login\":" + params.get("login") + ",\"Leverage\":" + leverage.get() + "}")
              : result("FAILED", "13", "{}");
          case "user/change_password" -> switch (passwordMode.get()) {
            case "REJECTED" -> result("FAILED", "3 Invalid parameters", "{}");
            case "UNKNOWN" -> result("UNKNOWN", "", "{}");
            default -> result("DONE", "0", "{}");
          };
          case "user/account/get" -> result("DONE", "0", "{\"Login\":" + params.get("login") + ",\"Equity\":" + equity.get() + (balance.get() == null ? "" : ",\"Balance\":" + balance.get()) + "}");
          case "position/get_total" -> result("DONE", "0", "{\"total\":" + positions.get() + "}");
          default -> result("FAILED", "3 Invalid parameters", "{}");
        };
      }
      byte[] b = out.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(200, b.length);
      ex.getResponseBody().write(b);
    }
  }

  private static String result(String outcome, String retcode, String answer) {
    return "{\"outcome\":\"" + outcome + "\",\"retcode\":\"" + retcode + "\",\"answer\":" + answer + "}";
  }

  /** 和模拟器一样的参数核对；没问题返回 null */
  static String problem(String command, Map<String, Object> params) {
    Set<String> allowed = ALLOWED.get(command);
    if (allowed == null) return "模拟器没有这条命令";
    Set<String> unknown = new TreeSet<>(params.keySet());
    unknown.removeAll(allowed);
    if (!unknown.isEmpty()) return "不认识的参数 " + unknown;
    Set<String> missing = new TreeSet<>(REQUIRED.get(command));
    missing.removeAll(params.keySet());
    if (!missing.isEmpty()) return "缺参数 " + missing;
    switch (command) {
      case "user/add" -> {
        if (!passwordOk(params.get("pass_main")) || !passwordOk(params.get("pass_investor"))) return "密码不合模拟器策略";
        long lev = Long.parseLong(String.valueOf(params.get("leverage")));
        if (lev < 1 || lev > 1000) return "杠杆要在 1～1000";
      }
      case "user/update" -> {
        if (params.containsKey("leverage")) {
          long lev = Long.parseLong(String.valueOf(params.get("leverage")));
          if (lev < 1 || lev > 1000) return "杠杆要在 1～1000";
        }
      }
      case "user/change_password" -> {
        if (!Set.of("main", "investor").contains(String.valueOf(params.get("type")))) return "type 只能是 main 或 investor";
        if (!passwordOk(params.get("password"))) return "密码不合模拟器策略";
      }
      default -> {
      }
    }
    return null;
  }

  private static boolean passwordOk(Object o) {
    String p = o == null ? null : String.valueOf(o);
    return p != null && p.length() >= 8 && p.matches(".*[A-Za-z].*") && p.matches(".*\\d.*");
  }
}
