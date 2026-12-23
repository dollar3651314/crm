package app.crm.admin.auth;

import app.crm.common.error.BizException;
import app.crm.restore.api.RestoreConfirmOps;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code crm restore-confirm} 进容器的入口（第 7 批 B7-4；技术方案 8.7 续、13.4）。两道关同 {@link OpsController}（只许本机 + 容器里的一次性令牌），
 * 新接口按任务书"OpsController 不再加方法"放这个新类；执行人已由宿主机脚本按允许名单核对，这里再核 --operator 本身（必填、限长、不许的字），
 * 不合格的记"拒绝·服务器命令"。
 */
@RestController
class RestoreOpsController {
  record PreviewReq(String operator, Map<String, String> identity) {}

  record ConfirmReq(String operator, Map<String, String> identity, String digest, Integer inputCount) {}

  private final OpsController ops;
  private final Reset2faService reset;
  private final RestoreConfirmOps confirm;

  RestoreOpsController(OpsController ops, Reset2faService reset, RestoreConfirmOps confirm) {
    this.ops = ops;
    this.reset = reset;
    this.confirm = confirm;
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
