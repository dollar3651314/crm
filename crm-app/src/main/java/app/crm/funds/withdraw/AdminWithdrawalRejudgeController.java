package app.crm.funds.withdraw;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 后台：资金管理 › 对账差异 · "出金已退回钱包后 TopUP 又付了"→ 改判已完成（第 6 批 B6-5；ZJ-06）。差异页的其余接口在 recon 的 AdminReconController。 */
@RestController
public class AdminWithdrawalRejudgeController {
  private final WithdrawalRejudgeService service;

  public AdminWithdrawalRejudgeController(WithdrawalRejudgeService service) {
    this.service = service;
  }

  @PostMapping("/api/admin/recon/diffs/{id}/rejudge")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> rejudge(@PathVariable long id, @RequestBody ReasonBody body, HttpServletRequest req) {
    return service.rejudge(AdminContext.of(req), id, body == null ? null : body.reason());
  }

  public record ReasonBody(String reason) {}
}
