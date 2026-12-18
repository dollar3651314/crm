package app.crm.common.web;

import app.crm.common.time.ServerTime;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 存活检查：Nginx → crm-app 这条路通不通（端到端冒烟用），顺带返回 crm 时钟的 UTC、服务器日和服务器时间相对 GMT 的小时数。不需要登录，不含任何业务数据。 */
@RestController
public class PingController {
  @GetMapping("/api/ping")
  public Map<String, Object> ping() {
    Instant now = Instant.now();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("status", "ok");
    m.put("utc", now.toString());
    m.put("serverDay", ServerTime.serverDay(now).toString());
    // 顶栏"服务器时间 GMT+2"标记用（Amos 2026-12-09 定）：偏移由后端按规则算，前端不写死，夏令时自动变 +3
    m.put("serverOffsetHours", ServerTime.offsetHours(now));
    return m;
  }
}
