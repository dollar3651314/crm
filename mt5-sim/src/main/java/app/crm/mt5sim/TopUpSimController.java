package app.crm.mt5sim;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * TopUP 模拟器的控制接口（crm-demo-env#1）：和 /sim/ 其他控制接口一样只在 dev、test profile 有，只在 crm-net 内网里能访问
 * （服务器上经 {@code crm topup-sim} 命令进容器调）。
 */
@RestController
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
@RequestMapping("/sim/topup")
public class TopUpSimController {
  private final TopUpSim topup;

  public TopUpSimController(TopUpSim topup) {
    this.topup = topup;
  }

  /** 现在的状态：在不在跑、到账、付款、最近的回调投递结果 */
  @GetMapping
  public Map<String, Object> state() {
    return WebApiController.ok(topup.state());
  }

  /**
   * 假装客户转账：{customerId: crm 客户号, chain: TRC20 | ERC20 | BSC, amount: "100.00"}。
   * 回 {eventId, type, status, response}：status 是 crm-app 收回调回的 HTTP 状态码（200 = 收下了）。
   * 模拟器没启动 → 409；参数不对 → 400。
   */
  @PostMapping("/deposit")
  public ResponseEntity<Map<String, Object>> deposit(@RequestBody Map<String, Object> b) {
    if (!topup.running()) return ResponseEntity.status(409).body(Map.of("retcode", "409 not running", "message", "TopUP 模拟器没启动（没配端口或 Key / 签名密钥）"));
    try {
      TopUpSim.Delivery d = topup.deposit(str(b, "customerId"), str(b, "chain"), str(b, "amount"));
      return ResponseEntity.ok(WebApiController.ok(d));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("retcode", "400 bad request", "message", e.getMessage()));
    }
  }

  /**
   * 回调重放（crm-topup-sim-faults#1）：{eventId: 到账回调的事件号, amount: 可选，换成这个金额 = 同一事件号不同金额}。
   * 回 {eventId, type, status, response}，同 deposit。模拟器没启动 → 409；没有这个事件号、金额不对 → 400（不发）。
   */
  @PostMapping("/replay")
  public ResponseEntity<Map<String, Object>> replay(@RequestBody Map<String, Object> b) {
    if (!topup.running()) return ResponseEntity.status(409).body(Map.of("retcode", "409 not running", "message", "TopUP 模拟器没启动（没配端口或 Key / 签名密钥）"));
    try {
      return ResponseEntity.ok(WebApiController.ok(topup.replay(str(b, "eventId"), str(b, "amount"))));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("retcode", "400 bad request", "message", e.getMessage()));
    }
  }

  /** 暂停服务（crm-topup-sim-faults#1）：{paused: true | false} → {paused, was}。paused 不是布尔值 → 400、不改 */
  @PostMapping("/pause")
  public ResponseEntity<Map<String, Object>> pause(@RequestBody Map<String, Object> b) {
    Object v = b == null ? null : b.get("paused");
    if (!(v instanceof Boolean on)) return ResponseEntity.badRequest().body(Map.of("retcode", "400 bad request", "message", "paused 要是 true 或 false"));
    boolean was = topup.setPaused(on);
    return ResponseEntity.ok(WebApiController.ok(Map.of("paused", on, "was", was)));
  }

  /**
   * 核对 crm 库里的入金地址和模拟器的客户登记（crm-sim-restore-topup#1，{@code crm sim-restore} 用）：
   * {customers: [{customerId, chain, address}]} → {missing, mismatched, total}。请求体不对 → 400；模拟器没启动 → 409
   */
  @PostMapping("/missing-customers")
  public ResponseEntity<Map<String, Object>> missingCustomers(@RequestBody Map<String, Object> b) {
    if (!topup.running()) return ResponseEntity.status(409).body(Map.of("retcode", "409 not running", "message", "TopUP 模拟器没启动（没配端口或 Key / 签名密钥）"));
    List<TopUpSim.CrmAddress> list = addresses(b);
    if (list == null) return badAddresses();
    return ResponseEntity.ok(WebApiController.ok(topup.checkCustomers(list)));
  }

  /**
   * 按 crm 库里的入金地址补登记（crm-sim-restore-topup#1，{@code crm sim-restore --confirm} 用）：请求体同上。
   * 都对得上 → 200 {added, skipped, mismatched: []}；有一条对不上 → 409 {retcode, message, answer: {mismatched}}，一条都不补。
   */
  @PostMapping("/restore-customers")
  public ResponseEntity<Map<String, Object>> restoreCustomers(@RequestBody Map<String, Object> b) {
    if (!topup.running()) return ResponseEntity.status(409).body(Map.of("retcode", "409 not running", "message", "TopUP 模拟器没启动（没配端口或 Key / 签名密钥）"));
    List<TopUpSim.CrmAddress> list = addresses(b);
    if (list == null) return badAddresses();
    Map<String, Object> r = topup.restoreCustomers(list);
    if (!((List<?>) r.get("mismatched")).isEmpty()) {
      return ResponseEntity.status(409).body(Map.of("retcode", "409 mismatched", "message", "有入金地址和 crm 库里的对不上，一条都没补", "answer", r));
    }
    return ResponseEntity.ok(WebApiController.ok(r));
  }

  /** {customers: [{customerId, chain, address}, …]}，每项三个都是字符串；不是这个形状 → null */
  private static List<TopUpSim.CrmAddress> addresses(Map<String, Object> b) {
    Object v = b == null ? null : b.get("customers");
    if (!(v instanceof List<?> l)) return null;
    List<TopUpSim.CrmAddress> out = new ArrayList<>();
    for (Object o : l) {
      if (!(o instanceof Map<?, ?> m) || !(m.get("customerId") instanceof String id) || !(m.get("chain") instanceof String c)
          || !(m.get("address") instanceof String a)) {
        return null;
      }
      out.add(new TopUpSim.CrmAddress(id, c, a));
    }
    return out;
  }

  private static ResponseEntity<Map<String, Object>> badAddresses() {
    return ResponseEntity.badRequest().body(Map.of("retcode", "400 bad request", "message", "customers 要是 [{customerId, chain, address}] 的列表"));
  }

  private static String str(Map<String, Object> b, String k) {
    Object v = b == null ? null : b.get(k);
    return v == null ? null : v.toString();
  }
}
