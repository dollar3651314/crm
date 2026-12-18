package app.crm.payment.deposit;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** TopUP 回调入口（技术方案 5.8 主路；不走后台 / 门户会话，签名在服务里验）。 */
@RestController
@RequestMapping("/api/webhook/topup")
public class TopUpCallbackController {
  private final TopUpCallbackService service;

  public TopUpCallbackController(TopUpCallbackService service) {
    this.service = service;
  }

  @PostMapping("/deposit")
  public Map<String, Object> deposit(@RequestBody String raw, HttpServletRequest request) {
    return service.handle(raw, headers(request));
  }

  private static Map<String, String> headers(HttpServletRequest request) {
    Map<String, String> out = new LinkedHashMap<>();
    Enumeration<String> names = request.getHeaderNames();
    while (names.hasMoreElements()) {
      String name = names.nextElement();
      out.put(name, request.getHeader(name));
    }
    return out;
  }
}
