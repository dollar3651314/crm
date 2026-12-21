package app.crm.risk.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.risk.api.Restrictions;
import app.crm.risk.internal.RiskRestrictionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 后台：风控 · 冻结佣金（第 5 批 B5-8，AC-17-54）：加 / 解除只认 FY-06；列表和限制出金共用 {@code GET /api/admin/risk/restrictions}。 */
@RestController
@RequestMapping("/api/admin/risk/commission-freezes")
public class AdminCommissionFreezesController {
  private final RiskRestrictionService service;

  public AdminCommissionFreezesController(RiskRestrictionService service) {
    this.service = service;
  }

  /** 冻结佣金：客户号（要是 IB）、原因、二次确认。 */
  public record FreezeReq(String customerNo, String reason, Boolean confirm) {}

  @PostMapping
  @RequiresPermission("FY-06")
  public Map<String, Object> add(@RequestBody(required = false) FreezeReq body, HttpServletRequest req) {
    FreezeReq b = body == null ? new FreezeReq(null, null, false) : body;
    return service.add(AdminContext.of(req), b.customerNo(), Restrictions.COMMISSION_FREEZE, b.reason(), Boolean.TRUE.equals(b.confirm()));
  }

  @PostMapping("/{id}/release")
  @RequiresPermission("FY-06")
  public Map<String, Object> release(@PathVariable long id, @RequestBody(required = false) AdminRestrictionsController.ReleaseReq body,
      HttpServletRequest req) {
    AdminRestrictionsController.ReleaseReq b = body == null ? new AdminRestrictionsController.ReleaseReq(null, false) : body;
    return service.release(AdminContext.of(req), id, Restrictions.COMMISSION_FREEZE, b.reason(), Boolean.TRUE.equals(b.confirm()));
  }
}
