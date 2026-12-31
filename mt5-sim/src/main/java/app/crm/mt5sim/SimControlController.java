package app.crm.mt5sim;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 只有模拟器才有的控制接口（真实 MT5 没有）：模拟客户成交、MT5 后台直接改余额 / 组 / 杠杆、
 * 注入异常、拨时钟、事件拉取和推送登记、清空数据。测试和联调用。
 * 默认关（mt5-sim.control-enabled=false，接口返回 404），只在 dev、test profile 打开。
 */
@RestController
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
@RequestMapping("/sim")
public class SimControlController {
  private final Mt5Sim sim;
  private final EventHub events;
  private final Faults faults;
  private final ServerClock clock;
  private final Session session;
  private final SmtpMock smtp;

  public SimControlController(Mt5Sim sim, EventHub events, Faults faults, ServerClock clock, Session session, SmtpMock smtp) {
    this.smtp = smtp;
    this.sim = sim;
    this.events = events;
    this.faults = faults;
    this.clock = clock;
    this.session = session;
  }

  /** 到现在为止回过几次推断标记（只增不减）：{count}。e2e 在每个用例前后各读一次（见 e2e/tests/fixtures.ts）。 */
  @GetMapping("/inferred-hits")
  public Map<String, Object> inferredHits() {
    // count：请求（用例）触发的；job：后台任务（X-Crm-Origin: job）触发的，按接口分，单列不算到用例头上
    return WebApiController.ok(Map.of("count", MarkerFilter.inferredHits(), "job", MarkerFilter.jobInferredHits()));
  }

  /** 会话状态：{valid, handshakes}（handshakes = 成功握手的次数，联调测试用它断言"确实重新握手了"）。 */
  @GetMapping("/session")
  public Map<String, Object> session() {
    return WebApiController.ok(Map.of("valid", session.valid(), "handshakes", session.handshakes()));
  }

  /** deal/get_batch 分页口径：{mode: "time_only"（默认，不认 offset）| "offset"} */
  @PostMapping("/batch-paging")
  public Map<String, Object> batchPaging(@RequestBody Map<String, Object> b) {
    sim.setBatchPaging(str(b, "mode"));
    return WebApiController.ok(Map.of("mode", sim.batchPaging()));
  }

  /** 晚 N 秒才查得到的成交到点后推不推事件：{mode: "never"（默认）| "on_visible"} */
  @PostMapping("/delayed-events")
  public Map<String, Object> delayedEvents(@RequestBody Map<String, Object> b) {
    sim.setDelayedEvents(str(b, "mode"));
    return WebApiController.ok(Map.of("mode", sim.delayedEvents()));
  }

  /** 开仓：{login, symbol, side: buy|sell, lots, price} */
  @PostMapping("/trade/open")
  public Map<String, Object> open(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.open(num(b, "login").longValue(), (String) b.get("symbol"), (String) b.get("side"),
        num(b, "lots").doubleValue(), num(b, "price").doubleValue()));
  }

  /** 平仓：{position, price, lots?}（不写 lots 就全平） */
  @PostMapping("/trade/close")
  public Map<String, Object> close(@RequestBody Map<String, Object> b) {
    Number lots = (Number) b.get("lots");
    return WebApiController.ok(sim.close(num(b, "position").longValue(), lots == null ? null : lots.doubleValue(),
        num(b, "price").doubleValue()));
  }

  /** 改报价（影响浮动盈亏和可用保证金）：{symbol, price} */
  @PostMapping("/price")
  public Map<String, Object> price(@RequestBody Map<String, Object> b) {
    sim.setPrice((String) b.get("symbol"), num(b, "price").doubleValue());
    return WebApiController.ok(null);
  }

  /** MT5 后台直接改余额（不经过 crm）：{login, amount, comment} */
  @PostMapping("/admin/balance")
  public Map<String, Object> adminBalance(@RequestBody Map<String, Object> b) {
    Object c = b.getOrDefault("comment", "manual");
    return WebApiController.ok(sim.balance(num(b, "login").longValue(), Model.DEAL_BALANCE, num(b, "amount").doubleValue(),
        c.toString(), false, "manager", lng(b, "visibleAfterSeconds")));
  }

  /** MT5 后台直接改组 / 杠杆 / 备注（不经过 crm）：{login, group?, leverage?, comment?} */
  @PostMapping("/admin/user")
  public Map<String, Object> adminUser(@RequestBody Map<String, Object> b) {
    Number lev = (Number) b.get("leverage");
    return WebApiController.ok(sim.userUpdate(num(b, "login").longValue(), (String) b.get("group"),
        lev == null ? null : lev.intValue(), null, str(b, "comment"), "manager"));
  }

  /** 登记异常：{path, mode, delayMs?, status?, times?}，见 Faults。 */
  /** crm-a-batch#3：模拟 MT5 后台直接删账号 {logins: [..]} → {deleted: [..]}；/admin/users/undelete 原样放回 */
  @PostMapping("/admin/users/delete")
  public Map<String, Object> deleteUsers(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(Map.of("deleted", sim.deleteUsers(logins(b))));
  }

  @PostMapping("/admin/users/undelete")
  public Map<String, Object> undeleteUsers(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(Map.of("restored", sim.undeleteUsers(logins(b))));
  }

  private static java.util.List<Long> logins(Map<String, Object> b) {
    return ((java.util.List<?>) b.get("logins")).stream().map(x -> Long.parseLong(String.valueOf(x))).toList();
  }

  @PostMapping("/faults")
  public Map<String, Object> addFault(@RequestBody Map<String, Object> b) {
    faults.add(Faults.fromJson(b));
    return WebApiController.ok(faults.list());
  }

  @DeleteMapping("/faults")
  public Map<String, Object> clearFaults() {
    faults.clear();
    return WebApiController.ok(null);
  }

  /**
   * 拨时钟：{utc: "2026-07-01T00:00:00Z"} 定在某一刻；{advanceSeconds: 86400} 往前拨（负数往回拨，"突变"）；
   * {skewSeconds: 5} 比真实时间快 5 秒并照常走（"偏差"）；{timeZone: "east" | "west"} 切换 /api/time/server 里 TimeZone 的语义。
   * "往返超过 2 秒"、"暂时不可用"用 /sim/faults 对 /api/time/server 做 delay_before、error。
   */
  @PostMapping("/clock")
  public Map<String, Object> clock(@RequestBody Map<String, Object> b) {
    if (b.get("skewSeconds") != null) clock.skew(num(b, "skewSeconds").longValue());
    if (b.get("utc") != null) clock.fixAt(Instant.parse(b.get("utc").toString()));
    if (b.get("advanceSeconds") != null) clock.advance(Duration.ofSeconds(num(b, "advanceSeconds").longValue()));
    if (b.get("timeZone") != null) clock.timeZoneSemantics(b.get("timeZone").toString());
    return WebApiController.ok(Map.of("Time", clock.nowServerSeconds(), "Utc", clock.nowUtc().toString()));
  }

  @DeleteMapping("/clock")
  public Map<String, Object> systemClock() {
    clock.useSystem();
    return WebApiController.ok(null);
  }

  // ---------- 品种和组（技术方案 12.3 第 2 类） ----------

  /** 增加或修改品种：{symbol, contractSize（新品种必填）, path?, tickValue?, digits?, currencyProfit?} */
  @PostMapping("/symbols")
  public Map<String, Object> putSymbol(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.putSymbol(str(b, "symbol"), str(b, "path"), dbl(b, "contractSize"), dbl(b, "tickValue"),
        b.get("digits") == null ? null : num(b, "digits").intValue(), str(b, "currencyProfit")));
  }

  @DeleteMapping("/symbols")
  public Map<String, Object> removeSymbol(@RequestParam String symbol) {
    sim.removeSymbol(symbol);
    return WebApiController.ok(null);
  }

  /** 增加组：{group, currency?} */
  @PostMapping("/groups")
  public Map<String, Object> addGroup(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.addGroup(str(b, "group"), str(b, "currency")));
  }

  @DeleteMapping("/groups")
  public Map<String, Object> removeGroup(@RequestParam String group) {
    sim.removeGroup(group);
    return WebApiController.ok(null);
  }

  /** 组里某个品种的设置：{group, symbol, spreadDiff?（覆盖点差）, commAgent?（代理佣金）} */
  @PostMapping("/groups/symbol")
  public Map<String, Object> groupSymbol(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.setGroupSymbol(str(b, "group"), str(b, "symbol"),
        b.get("spreadDiff") == null ? null : num(b, "spreadDiff").intValue(), dbl(b, "commAgent")));
  }

  /** 组掩码语义：{mode: "current"（按账号现在的组）| "at_deal"（按成交时的组）} */
  @PostMapping("/mask-mode")
  public Map<String, Object> maskMode(@RequestBody Map<String, Object> b) {
    sim.setMaskMode(str(b, "mode"));
    return WebApiController.ok(Map.of("mode", sim.maskMode()));
  }

  // ---------- 直接造成交（技术方案 12.3 第 3 类） ----------

  /**
   * 插入一笔成交：{login, deal?（指定号）, time?（服务器时间秒）, action?, entry?（0 IN / 1 OUT / 2 INOUT / 3 OUT_BY）, symbol?,
   * volume?（原值，手数 × 10000）, volumeClosed?, price?, profit?, comment?, positionId?, group?, visibleAfterSeconds?}
   */
  @PostMapping("/deals")
  public Map<String, Object> insertDeal(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.insertDeal(new Mt5Sim.DealSpec(lng(b, "deal"), num(b, "login").longValue(),
        b.get("action") == null ? null : num(b, "action").intValue(), b.get("entry") == null ? null : num(b, "entry").intValue(),
        str(b, "symbol"), lng(b, "volume"), lng(b, "volumeClosed"), dbl(b, "price"), dbl(b, "profit"), str(b, "comment"),
        lng(b, "time"), lng(b, "positionId"), str(b, "group"), lng(b, "visibleAfterSeconds"))));
  }

  /** 同一秒造很多笔平仓成交：{login, count, symbol, time?} */
  @PostMapping("/deals/bulk")
  public Map<String, Object> insertDeals(@RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.insertDeals(num(b, "login").longValue(), num(b, "count").intValue(), str(b, "symbol"), lng(b, "time")));
  }

  /** 查一笔成交（只读，crm-sim-console#2：后台测试环境页"查看某笔成交"用）；没有 → 13 Not found */
  @GetMapping("/deals/{deal}")
  public Map<String, Object> getDeal(@PathVariable long deal) {
    return WebApiController.ok(sim.deal(deal));
  }

  /** 事后改：{volume?, profit?, comment?, time?} */
  @PatchMapping("/deals/{deal}")
  public Map<String, Object> editDeal(@PathVariable long deal, @RequestBody Map<String, Object> b) {
    return WebApiController.ok(sim.editDeal(deal, lng(b, "volume"), dbl(b, "profit"), str(b, "comment"), lng(b, "time")));
  }

  @DeleteMapping("/deals/{deal}")
  public Map<String, Object> deleteDeal(@PathVariable long deal) {
    sim.deleteDeal(deal);
    return WebApiController.ok(null);
  }

  /** 拉事件：after = 上次拿到的最大 Seq。 */
  @GetMapping("/events")
  public Map<String, Object> events(@RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "1000") int limit) {
    sim.flushDueEvents();
    return WebApiController.ok(events.after(after, Math.min(Math.max(limit, 1), 1000)));
  }

  /** 登记推送地址：{url}。 */
  @PostMapping("/subscriptions")
  public Map<String, Object> subscribe(@RequestBody Map<String, Object> b) {
    events.subscribe((String) b.get("url"));
    return WebApiController.ok(null);
  }

  /** 假邮箱收到的信（见 SmtpMock）：{port, mails:[{id, from, to, subject, text, receivedAt}]}（新的在后）；to = 只看发给这个地址的。原文不返回。receivedAt 是 UTC ISO 时刻（crm 后台"模拟邮箱"页用）。 */
  @GetMapping("/mails")
  public Map<String, Object> mails(@RequestParam(required = false) String to) {
    var list = smtp.list(to).stream()
        .map(m -> Map.<String, Object>of("id", m.id(), "from", m.from(), "to", m.to(), "subject", m.subject(), "text", m.text(), "receivedAt", m.receivedAt().toString()))
        .toList();
    return WebApiController.ok(Map.of("port", smtp.port(), "mails", list));
  }

  /** 清空假邮箱。 */
  @DeleteMapping("/mails")
  public Map<String, Object> clearMails() {
    smtp.clear();
    return WebApiController.ok(null);
  }

  /** 假的外部心跳服务（crm 第 6 批 B6-7，N14）：编号 → 收到几次。测试环境 crm-app 的 CRM_HEARTBEAT_URL 指向 /sim/heartbeat/{编号} */
  private final Map<String, java.util.concurrent.atomic.AtomicLong> heartbeats = new java.util.concurrent.ConcurrentHashMap<>();
  private static final java.util.regex.Pattern HEARTBEAT_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,64}");

  /**
   * 收一次心跳（照 Healthchecks.io 的报到网址：GET / POST 都算一次，回纯文本 OK）。编号只许字母、数字、- 和 _，最长 64，否则 400。
   * 只有控制接口开着（dev、test profile）才有，生产编排里没有模拟器。
   */
  @org.springframework.web.bind.annotation.RequestMapping(value = "/heartbeat/{id}", method = {org.springframework.web.bind.annotation.RequestMethod.GET,
      org.springframework.web.bind.annotation.RequestMethod.POST}, produces = "text/plain")
  public org.springframework.http.ResponseEntity<String> heartbeat(@org.springframework.web.bind.annotation.PathVariable String id) {
    if (!HEARTBEAT_ID.matcher(id).matches()) return org.springframework.http.ResponseEntity.badRequest().body("bad id");
    heartbeats.computeIfAbsent(id, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    return org.springframework.http.ResponseEntity.ok("OK");
  }

  /** 每个编号收到几次心跳：{counts: {编号: 次数}} */
  @GetMapping("/heartbeats")
  public Map<String, Object> heartbeats() {
    Map<String, Long> counts = new java.util.TreeMap<>();
    heartbeats.forEach((k, v) -> counts.put(k, v.get()));
    return WebApiController.ok(Map.of("counts", counts));
  }

  /** 清空心跳计数 */
  @DeleteMapping("/heartbeats")
  public Map<String, Object> clearHeartbeats() {
    heartbeats.clear();
    return WebApiController.ok(null);
  }

  /** 清空全部数据、异常、推送登记、会话状态、假邮箱、心跳计数，时钟回到系统时间。 */
  @PostMapping("/reset")
  public Map<String, Object> reset() {
    heartbeats.clear();
    sim.reset();
    events.reset();
    faults.clear();
    session.reset();
    smtp.clear();
    clock.useSystem();
    return WebApiController.ok(null);
  }

  @ExceptionHandler(Mt5Error.class)
  public Map<String, Object> error(Mt5Error e) {
    return Map.of("retcode", e.retcode(), "message", e.getMessage());
  }

  private static String str(Map<String, Object> b, String k) {
    Object v = b.get(k);
    return v == null ? null : v.toString();
  }

  private static Long lng(Map<String, Object> b, String k) {
    return b.get(k) == null ? null : num(b, k).longValue();
  }

  private static Double dbl(Map<String, Object> b, String k) {
    return b.get(k) == null ? null : num(b, k).doubleValue();
  }

  private static Number num(Map<String, Object> b, String k) {
    Object v = b.get(k);
    if (!(v instanceof Number n)) throw new Mt5Error(Mt5Error.PARAMS, k + " 必填且要是数字");
    return n;
  }
}
