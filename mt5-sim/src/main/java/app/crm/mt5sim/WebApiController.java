package app.crm.mt5sim;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 贴近 MT5 Web API 的接口：路径照 MT5 Web API 的命令名（/api/user/add、/api/trade/balance、/api/deal/get_page…），
 * 参数可以放查询串或 JSON 正文（名字不分大小写），返回 {"retcode":"0 Done","answer":...}。
 * 和真实 Web API 的差异写在 agents 仓库的接口清单里（例如这里不校验 Manager 账号、不要求先登录）。
 */
@RestController
@RequestMapping("/api")
public class WebApiController {
  private final Mt5Sim sim;
  private final ServerClock clock;
  private final Session session;

  public WebApiController(Mt5Sim sim, ServerClock clock, Session session) {
    this.sim = sim;
    this.clock = clock;
    this.session = session;
  }

  // ---- 登录握手（不校验 Manager 账号，只回随机串；start → answer 做完才算一次握手，会话作废后靠它恢复，见 Session） ----
  @RequestMapping("/auth/start")
  public Map<String, Object> authStart() {
    session.start();
    return ok(Map.of("srv_rand", UUID.randomUUID().toString().replace("-", "")));
  }

  @RequestMapping("/auth/answer")
  public Map<String, Object> authAnswer() {
    if (!session.answer()) throw new Mt5Error(Mt5Error.PARAMS, "先调 auth/start");
    return ok(Map.of("cli_rand_answer", UUID.randomUUID().toString().replace("-", "")));
  }

  @RequestMapping("/test/access")
  public Map<String, Object> access() {
    return ok(null);
  }

  // ---- 账号 ----
  @RequestMapping("/user/add")
  public Map<String, Object> userAdd(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    P p = new P(q, body);
    return ok(sim.userAdd(p.lng("login"), p.str("group"), p.integer("leverage"), p.str("name"), p.str("email"),
        p.str("pass_main"), p.str("pass_investor"), p.str("comment")));
  }

  @RequestMapping("/user/get")
  public Map<String, Object> userGet(@RequestParam Map<String, String> q) {
    return ok(sim.userGet(new P(q, null).req("login")));
  }

  @RequestMapping("/user/update")
  public Map<String, Object> userUpdate(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    P p = new P(q, body);
    return ok(sim.userUpdate(p.req("login"), p.str("group"), p.integer("leverage"), p.str("name"), p.str("comment"), "webapi"));
  }

  @RequestMapping("/user/change_password")
  public Map<String, Object> changePassword(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    P p = new P(q, body);
    sim.changePassword(p.req("login"), p.str("type"), p.str("password"));
    return ok(null);
  }

  @RequestMapping("/user/check_password")
  public Map<String, Object> checkPassword(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    P p = new P(q, body);
    if (!sim.checkPassword(p.req("login"), p.str("type"), p.str("password"))) {
      throw new Mt5Error("3006 Invalid password", "密码不对");
    }
    return ok(null);
  }

  @RequestMapping("/user/account/get")
  public Map<String, Object> account(@RequestParam Map<String, String> q) {
    return ok(sim.account(new P(q, null).req("login")));
  }

  /** 不带 group 时返回全部组名（B 阶段的形状，保持兼容）；带 group 时返回这个组的详情。 */
  @RequestMapping("/group/get")
  public Map<String, Object> groups(@RequestParam Map<String, String> q) {
    String g = new P(q, null).str("group");
    return ok(g == null ? sim.groups() : sim.groupGet(g));
  }

  // ---- 批量接口（技术方案 4.4 第 14～21 项）：全部"推断实现"，响应头带 X-Mt5-Sim-Inferred（见 MarkerFilter） ----
  @RequestMapping("/group/total")
  public Map<String, Object> groupTotal() {
    return ok(Map.of("total", sim.groupTotal()));
  }

  @RequestMapping("/group/next")
  public Map<String, Object> groupNext(@RequestParam Map<String, String> q) {
    return ok(sim.groupNext(Math.toIntExact(new P(q, null).req("index"))));
  }

  @RequestMapping("/symbol/total")
  public Map<String, Object> symbolTotal() {
    return ok(Map.of("total", sim.symbolTotal()));
  }

  @RequestMapping("/symbol/next")
  public Map<String, Object> symbolNext(@RequestParam Map<String, String> q) {
    return ok(sim.symbolNext(Math.toIntExact(new P(q, null).req("index"))));
  }

  @RequestMapping("/symbol/get_group")
  public Map<String, Object> symbolGetGroup(@RequestParam Map<String, String> q) {
    P p = new P(q, null);
    return ok(sim.symbolGetGroup(p.str("symbol"), p.str("group")));
  }

  @RequestMapping("/user/logins")
  public Map<String, Object> userLogins(@RequestParam Map<String, String> q) {
    return ok(sim.userLogins(new P(q, null).str("group")));
  }

  /** login 写成逗号分隔的登录号。 */
  @RequestMapping("/user/get_batch")
  public Map<String, Object> userGetBatch(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    return ok(sim.userGetBatch(new P(q, body).logins()));
  }

  @RequestMapping("/user/account/get_batch")
  public Map<String, Object> accountGetBatch(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    return ok(sim.accountGetBatch(new P(q, body).logins()));
  }

  /**
   * 按组掩码 + 服务器时间段拉成交（每次最多 1000）。分页方式【推断，T5 实测】，两种口径可切换（/sim/batch-paging，测试审查 🔴3）：
   * {@code time_only}（默认，更保守）不认 offset / total，按成交时间（同一秒按 deal 号）排序返回前 1000 笔，调用方只能挪时间起点；
   * {@code offset} 认 offset / total。
   */
  @RequestMapping("/deal/get_batch")
  public Map<String, Object> dealGetBatch(@RequestParam Map<String, String> q) {
    P p = new P(q, null);
    List<Map<String, Object>> all = sim.dealGetBatch(p.str("group"), p.req("from"), p.req("to"));
    if ("offset".equals(sim.batchPaging())) return ok(page(all, p));
    return ok(all.subList(0, Math.min(all.size(), Mt5Sim.BATCH_DEALS_MAX)));
  }

  // ---- 余额 ----
  @RequestMapping("/trade/balance")
  public Map<String, Object> balance(@RequestParam Map<String, String> q, @RequestBody(required = false) Map<String, Object> body) {
    P p = new P(q, body);
    Integer type = p.integer("type");
    Double amount = p.dbl("balance");
    if (amount == null) throw new Mt5Error(Mt5Error.PARAMS, "balance 必填");
    return ok(sim.balance(p.req("login"), type == null ? Model.DEAL_BALANCE : type, amount, p.str("comment"),
        "1".equals(p.str("check_margin")), "webapi"));
  }

  // ---- 持仓、成交 ----
  @RequestMapping("/position/get_total")
  public Map<String, Object> positionTotal(@RequestParam Map<String, String> q) {
    return ok(Map.of("total", sim.positions(new P(q, null).req("login")).size()));
  }

  @RequestMapping("/position/get_page")
  public Map<String, Object> positionPage(@RequestParam Map<String, String> q) {
    P p = new P(q, null);
    return ok(page(sim.positions(p.req("login")), p));
  }

  @RequestMapping("/deal/get")
  public Map<String, Object> deal(@RequestParam Map<String, String> q) {
    return ok(sim.deal(new P(q, null).req("ticket")));
  }

  @RequestMapping("/deal/get_total")
  public Map<String, Object> dealTotal(@RequestParam Map<String, String> q) {
    P p = new P(q, null);
    return ok(Map.of("total", sim.deals(p.lng("login"), p.req("from"), p.req("to")).size()));
  }

  /** 按服务器时间段拉 deal：from / to 是 MT5 服务器时间秒数（两头都含），offset / total 分页（total 最多 1000）。 */
  @RequestMapping("/deal/get_page")
  public Map<String, Object> dealPage(@RequestParam Map<String, String> q) {
    P p = new P(q, null);
    return ok(page(sim.deals(p.lng("login"), p.req("from"), p.req("to")), p));
  }

  // ---- 服务器时间 ----
  @RequestMapping("/time/server")
  public Map<String, Object> time() {
    var now = clock.nowUtc();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("Time", clock.toServerSeconds(now));
    m.put("TimeZone", clock.timeZoneMinutes(now));
    m.put("Rule", clock.rule());
    return ok(m);
  }

  @ExceptionHandler(Mt5Error.class)
  public Map<String, Object> error(Mt5Error e) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("retcode", e.retcode());
    m.put("message", e.getMessage());
    return m;
  }

  private static List<Map<String, Object>> page(List<Map<String, Object>> all, P p) {
    Long offset = p.lng("offset");
    Long total = p.lng("total");
    int from = (int) Math.min(all.size(), offset == null ? 0 : Math.max(0, offset));
    int n = (int) Math.min(1000, total == null ? 1000 : Math.max(0, total));
    return all.subList(from, Math.min(all.size(), from + n));
  }

  static Map<String, Object> ok(Object answer) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("retcode", "0 Done");
    if (answer != null) m.put("answer", answer);
    return m;
  }

  /** 参数：查询串和 JSON 正文合在一起，名字不分大小写。 */
  static final class P {
    private final Map<String, Object> v = new HashMap<>();

    P(Map<String, String> query, Map<String, Object> body) {
      if (body != null) body.forEach((k, x) -> v.put(k.toLowerCase(Locale.ROOT), x));
      if (query != null) query.forEach((k, x) -> v.put(k.toLowerCase(Locale.ROOT), x));
    }

    String str(String k) {
      Object x = v.get(k);
      return x == null ? null : x.toString();
    }

    Long lng(String k) {
      String s = str(k);
      if (s == null || s.isBlank()) return null;
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException e) {
        throw new Mt5Error(Mt5Error.PARAMS, k + " 不是整数");
      }
    }

    long req(String k) {
      Long x = lng(k);
      if (x == null) throw new Mt5Error(Mt5Error.PARAMS, k + " 必填");
      return x;
    }

    /** 逗号分隔的登录号（login 参数）。 */
    java.util.List<Long> logins() {
      String s = str("login");
      if (s == null || s.isBlank()) throw new Mt5Error(Mt5Error.PARAMS, "login 必填");
      java.util.List<Long> out = new java.util.ArrayList<>();
      for (String x : s.replaceAll("[\\[\\]\\s]", "").split(",")) {
        if (x.isEmpty()) continue;
        try {
          out.add(Long.parseLong(x));
        } catch (NumberFormatException e) {
          throw new Mt5Error(Mt5Error.PARAMS, "login 不是整数：" + x);
        }
      }
      return out;
    }

    Integer integer(String k) {
      Long x = lng(k);
      return x == null ? null : Math.toIntExact(x);
    }

    Double dbl(String k) {
      String s = str(k);
      if (s == null || s.isBlank()) return null;
      try {
        return Double.parseDouble(s.trim());
      } catch (NumberFormatException e) {
        throw new Mt5Error(Mt5Error.PARAMS, k + " 不是数字");
      }
    }
  }
}
