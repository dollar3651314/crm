package app.crm.payment.deposit;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 后台：资金管理 › 对账差异 · TopUP 缺单"补单入账（按实付金额）"（第 6 批 B6-4；ZJ-06）。差异页的其余接口在 recon 的 AdminReconController。 */
@RestController
public class AdminDepositMakeupController {
  private final DepositMakeupService service;

  public AdminDepositMakeupController(DepositMakeupService service) {
    this.service = service;
  }

  @PostMapping("/api/admin/recon/diffs/{id}/makeup")
  @RequiresPermission("ZJ-06")
  public Map<String, Object> makeup(@PathVariable long id, HttpServletRequest req) {
    return service.makeup(AdminContext.of(req), id);
  }
}
