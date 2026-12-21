package app.crm.risk.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.risk.internal.RiskRestrictionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台：风控 · 客户限制（B4-2；路径写死 /api/admin/risk/restrictions，登记在 DataScopeEndpointsTest）。 */
@RestController
@RequestMapping("/api/admin/risk/restrictions")
public class AdminRestrictionsController {
  private final RiskRestrictionService service;

  public AdminRestrictionsController(RiskRestrictionService service) {
    this.service = service;
  }

  /** 加限制：客户号、类型（本批只认 WITHDRAWAL）、原因、二次确认。 */
  public record AddReq(String customerNo, String type, String reason, Boolean confirm) {}

  /** 解除限制：原因、二次确认。 */
  public record ReleaseReq(String reason, Boolean confirm) {}

  @GetMapping
  @RequiresPermission({"FK-02", "FY-06"}) // B5-8：只有 FY-06 的（财务）只看到冻结佣金这一种，服务里按权限过滤
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String status,
      HttpServletRequest req) {
    return service.list(AdminContext.of(req), size, after, status);
  }

  @PostMapping
  @RequiresPermission({"FK-01", "FY-06"}) // 限制出金 FK-01、冻结佣金 FY-06（B5-8，AC-17-54），按种类在服务里再卡
  public Map<String, Object> add(@RequestBody(required = false) AddReq body, HttpServletRequest req) {
    AddReq b = body == null ? new AddReq(null, null, null, false) : body;
    return service.add(AdminContext.of(req), b.customerNo(), b.type(), b.reason(), Boolean.TRUE.equals(b.confirm()));
  }

  @PostMapping("/{id}/release")
  @RequiresPermission({"FK-01", "FY-06"}) // 同上，按这条限制的种类在服务里再卡
  public Map<String, Object> release(@PathVariable long id, @RequestBody(required = false) ReleaseReq body,
      HttpServletRequest req) {
    ReleaseReq b = body == null ? new ReleaseReq(null, false) : body;
    return service.release(AdminContext.of(req), id, b.reason(), Boolean.TRUE.equals(b.confirm()));
  }
}
