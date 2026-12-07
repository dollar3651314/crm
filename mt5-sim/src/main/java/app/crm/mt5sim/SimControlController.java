package app.crm.mt5sim;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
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

  public SimControlController(Mt5Sim sim, EventHub events, Faults faults, ServerClock clock) {
    this.sim = sim;
    this.events = events;
    this.faults = faults;
    this.clock = clock;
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
        c.toString(), false, "manager"));
  }

  /** MT5 后台直接改组 / 杠杆（不经过 crm）：{login, group?, leverage?} */
  @PostMapping("/admin/user")
  public Map<String, Object> adminUser(@RequestBody Map<String, Object> b) {
    Number lev = (Number) b.get("leverage");
    return WebApiController.ok(sim.userUpdate(num(b, "login").longValue(), (String) b.get("group"),
        lev == null ? null : lev.intValue(), null, "manager"));
  }

  /** 登记异常：{path, mode, delayMs?, status?, times?}，见 Faults。 */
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

  /** 拨时钟：{utc: "2026-07-01T00:00:00Z"} 定在某一刻，或 {advanceSeconds: 86400} 往前拨。 */
  @PostMapping("/clock")
  public Map<String, Object> clock(@RequestBody Map<String, Object> b) {
    if (b.get("utc") != null) clock.fixAt(Instant.parse(b.get("utc").toString()));
    if (b.get("advanceSeconds") != null) clock.advance(Duration.ofSeconds(num(b, "advanceSeconds").longValue()));
    return WebApiController.ok(Map.of("Time", clock.nowServerSeconds(), "Utc", clock.nowUtc().toString()));
  }

  @DeleteMapping("/clock")
  public Map<String, Object> systemClock() {
    clock.useSystem();
    return WebApiController.ok(null);
  }

  /** 拉事件：after = 上次拿到的最大 Seq。 */
  @GetMapping("/events")
  public Map<String, Object> events(@RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "1000") int limit) {
    return WebApiController.ok(events.after(after, Math.min(Math.max(limit, 1), 1000)));
  }

  /** 登记推送地址：{url}。 */
  @PostMapping("/subscriptions")
  public Map<String, Object> subscribe(@RequestBody Map<String, Object> b) {
    events.subscribe((String) b.get("url"));
    return WebApiController.ok(null);
  }

  /** 清空全部数据、异常、推送登记，时钟回到系统时间。 */
  @PostMapping("/reset")
  public Map<String, Object> reset() {
    sim.reset();
    events.reset();
    faults.clear();
    clock.useSystem();
    return WebApiController.ok(null);
  }

  @ExceptionHandler(Mt5Error.class)
  public Map<String, Object> error(Mt5Error e) {
    return Map.of("retcode", e.retcode(), "message", e.getMessage());
  }

  private static Number num(Map<String, Object> b, String k) {
    Object v = b.get(k);
    if (!(v instanceof Number n)) throw new Mt5Error(Mt5Error.PARAMS, k + " 必填且要是数字");
    return n;
  }
}
