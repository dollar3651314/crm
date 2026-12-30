package app.crm.mt5sim;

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

  private static String str(Map<String, Object> b, String k) {
    Object v = b == null ? null : b.get(k);
    return v == null ? null : v.toString();
  }
}
