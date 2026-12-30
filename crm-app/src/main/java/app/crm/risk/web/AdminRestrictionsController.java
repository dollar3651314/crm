package app.crm.risk.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.common.error.BizException;
import app.crm.risk.api.Restrictions;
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

  /** 加限制：客户号、类型（可不填 = 限制出金；填了只认 WITHDRAWAL、OPEN_ACCOUNT_BAN）、原因、二次确认。 */
  public record AddReq(String customerNo, String type, String reason, Boolean confirm) {}

  /** 解除限制：原因、二次确认。 */
  public record ReleaseReq(String reason, Boolean confirm) {}

  @GetMapping
  @RequiresPermission({"FK-02", "FY-06"}) // 读接口（多值只用于读，B171）。B5-8：只有 FY-06 的（财务）只看到冻结佣金这一种，服务里按权限过滤
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, @RequestParam(required = false) String status,
      @RequestParam(required = false) String span, @RequestParam(required = false) String from, @RequestParam(required = false) String to,
      HttpServletRequest req) {
    // 第 6 批 B6-9g LB-2（AC-35-06 L14）：按加的时间；"前端显式发"，不带时间参数不筛
    return service.list(AdminContext.of(req), size, after, status, span, from, to);
  }

  /** 加限制出金（FK-01）。冻结佣金走 {@code /api/admin/risk/commission-freezes}（B5-8：写接口按种类拆路径，一个路径只标一个权限点，B171） */
  @PostMapping
  @RequiresPermission("FK-01")
  public Map<String, Object> add(@RequestBody(required = false) AddReq body, HttpServletRequest req) {
    AddReq b = body == null ? new AddReq(null, null, null, false) : body;
    String type = b.type() == null || b.type().isBlank() ? Restrictions.WITHDRAWAL : b.type().strip().toUpperCase(java.util.Locale.ROOT);
    // crm-regression-fix-a#1：禁开新账号和限制出金同一个入口、同一个权限点（FK-01）
    if (!Restrictions.WITHDRAWAL.equals(type) && !Restrictions.OPEN_ACCOUNT_BAN.equals(type)) {
      throw new BizException(400, "RESTRICTION_TYPE_UNSUPPORTED", "这里只加限制出金、禁开新账号；冻结佣金请用冻结佣金入口");
    }
    return service.add(AdminContext.of(req), b.customerNo(), type, b.reason(), Boolean.TRUE.equals(b.confirm()));
  }

  /** 解除限制出金、禁开新账号（FK-01）；冻结佣金那行要走 {@code /commission-freezes/{id}/release} */
  @PostMapping("/{id}/release")
  @RequiresPermission("FK-01")
  public Map<String, Object> release(@PathVariable long id, @RequestBody(required = false) ReleaseReq body,
      HttpServletRequest req) {
    ReleaseReq b = body == null ? new ReleaseReq(null, false) : body;
    return service.release(AdminContext.of(req), id, Restrictions.WITHDRAWAL, b.reason(), Boolean.TRUE.equals(b.confirm()));
  }
}
