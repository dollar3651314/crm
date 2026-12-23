package app.crm.admin.auth;

import app.crm.common.error.BizException;
import app.crm.restore.api.RestoreConfirmOps;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 7 批恢复数据的服务器命令入口（任务书第一页第二节：新接口放新类，OpsController 不再加方法）。关卡和 OpsController 一样（本机来源 + 容器里的随机令牌）。
 * <ul>
 *   <li>B7-6 #158 审查 🟡3：{@code crm restore --verify-only} 起来后问 crm-app <b>实际生效</b>的 profile——容器环境变量 SPRING_PROFILES_ACTIVE 会被
 *   {@code JAVA_TOOL_OPTIONS} / {@code SPRING_APPLICATION_JSON} 里的 {@code spring.profiles.active} 压过，只看环境变量会看错。只回 profile 名。</li>
 *   <li>B7-4：{@code crm restore-confirm} 的预览 / 确认；执行人已由宿主机脚本按允许名单核对，这里再核 --operator 本身（必填、限长、不许的字），
 *   不合格的记"拒绝·服务器命令"。</li>
 * </ul>
 */
@RestController
class RestoreOpsController {
  record PreviewReq(String operator, Map<String, String> identity) {}

  record ConfirmReq(String operator, Map<String, String> identity, String digest, Integer inputCount) {}

  private final OpsController ops;
  private final Environment env;
  private final Reset2faService reset;
  private final RestoreConfirmOps confirm;

  RestoreOpsController(OpsController ops, Environment env, Reset2faService reset, RestoreConfirmOps confirm) {
    this.ops = ops;
    this.env = env;
    this.reset = reset;
    this.confirm = confirm;
  }

  @PostMapping("/internal/ops/profiles")
  Map<String, Object> profiles(HttpServletRequest req) {
    ops.check(req);
    return Map.of("profiles", List.of(env.getActiveProfiles()));
  }

  /** 预览：列清单（不改任何东西，记一行 restore_confirm_log）；不在待确认、有挡确认的单 → 409 */
  @PostMapping("/internal/ops/restore/confirm-preview")
  Map<String, Object> preview(@RequestBody PreviewReq r, HttpServletRequest req) {
    ops.check(req);
    checkOperator(r.operator(), r.identity());
    return confirm.preview(r.operator().strip(), Reset2faService.serverActorName(r.identity(), r.operator()), OpsController.identity(r.identity()));
  }

  /** 确认：带回预览的摘要和输入的总笔数，对上才清 restore.pending；对不上 409、什么都不改 */
  @PostMapping("/internal/ops/restore/confirm")
  Map<String, Object> confirm(@RequestBody ConfirmReq r, HttpServletRequest req) {
    ops.check(req);
    checkOperator(r.operator(), r.identity());
    return confirm.confirm(r.operator().strip(), Reset2faService.serverActorName(r.identity(), r.operator()), OpsController.identity(r.identity()), r.digest(),
        r.inputCount());
  }

  private void checkOperator(String operator, Map<String, String> identity) {
    try {
      Reset2faService.checkOperator(operator);
    } catch (BizException e) {
      reset.serverRefused("restore-confirm", operator, e.getMessage(), OpsController.identity(identity));
      throw e;
    }
  }
}
