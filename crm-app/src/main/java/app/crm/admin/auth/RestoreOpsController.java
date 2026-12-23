package app.crm.admin.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 7 批恢复数据的服务器命令入口（任务书第一页第二节：新接口放新类，OpsController 不再加方法）。关卡和 OpsController 一样（本机来源 + 容器里的随机令牌）。
 * <p>B7-6 #158 审查 🟡3：{@code crm restore --verify-only} 起来后问 crm-app <b>实际生效</b>的 profile——容器环境变量 SPRING_PROFILES_ACTIVE 会被
 * {@code JAVA_TOOL_OPTIONS} / {@code SPRING_APPLICATION_JSON} 里的 {@code spring.profiles.active} 压过，只看环境变量会看错。只回 profile 名。
 */
@RestController
class RestoreOpsController {
  private final OpsController ops;
  private final Environment env;

  RestoreOpsController(OpsController ops, Environment env) {
    this.ops = ops;
    this.env = env;
  }

  @PostMapping("/internal/ops/profiles")
  Map<String, Object> profiles(HttpServletRequest req) {
    ops.check(req);
    return Map.of("profiles", List.of(env.getActiveProfiles()));
  }
}
