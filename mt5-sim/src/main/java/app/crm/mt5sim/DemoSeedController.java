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
 * 灌演示数据的控制接口（crm-demo-env#1）：和 /sim/ 其他控制接口一样只在 dev、test profile 有、只在 crm-net 内网里能访问，
 * 服务器上由 {@code crm demo-seed} 进容器调（先经 crm-app 拿演示管理员的邀请令牌）。
 */
@RestController
@ConditionalOnProperty(prefix = "mt5-sim", name = "control-enabled", havingValue = "true")
@RequestMapping("/sim/demo")
public class DemoSeedController {
  private final DemoSeeder seeder;

  public DemoSeedController(DemoSeeder seeder) {
    this.seeder = seeder;
  }

  /**
   * 开始灌：{token: 演示管理员邀请令牌, email: 演示管理员邮箱, resume: 接着灌（crm-demo-env#3，可省，默认 false）}。
   * 202 = 开始了；409 = 正在灌、灌过了又没说接着灌、TopUP 模拟器没起；400 = 参数不对
   */
  @PostMapping("/seed")
  public ResponseEntity<Map<String, Object>> seed(@RequestBody Map<String, Object> b) {
    try {
      boolean resume = "true".equals(str(b, "resume"));
      if (!seeder.start(str(b, "token"), str(b, "email"), resume)) {
        return ResponseEntity.status(409).body(Map.of("retcode", "409 busy", "message",
            resume ? "这个模拟器正在灌演示数据，等它结束再接着灌" : "这个模拟器已经在灌或灌过演示数据了（中断了要接着灌：crm demo-seed --resume）"));
      }
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("retcode", "400 bad request", "message", e.getMessage()));
    } catch (IllegalStateException e) {
      return ResponseEntity.status(409).body(Map.of("retcode", "409 not ready", "message", e.getMessage()));
    }
    return ResponseEntity.accepted().body(WebApiController.ok(seeder.status()));
  }

  /** 进度（不含密码） */
  @GetMapping("/seed")
  public Map<String, Object> status() {
    return WebApiController.ok(seeder.status());
  }

  /** 灌完的结果（含生成的密码、2FA 密钥）：只给一次，第二次 404 */
  @PostMapping("/result")
  public ResponseEntity<Map<String, Object>> result() {
    Map<String, Object> r = seeder.takeResult();
    if (r == null) return ResponseEntity.status(404).body(Map.of("retcode", "404 not found", "message", "没有结果（还没灌完，或已经取过一次）"));
    return ResponseEntity.ok(WebApiController.ok(r));
  }

  private static String str(Map<String, Object> b, String k) {
    Object v = b == null ? null : b.get(k);
    return v == null ? null : v.toString();
  }
}
