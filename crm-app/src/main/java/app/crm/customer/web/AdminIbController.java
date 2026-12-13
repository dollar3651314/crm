package app.crm.customer.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.customer.internal.IbPromoService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台 IB 推广码、默认上级、账号归属（B2-6）。换归属是高风险，审计留原因。 */
@RestController
@RequestMapping("/api/admin/ib")
public class AdminIbController {
  public record CodeReq(Long ibId, String group) {}

  public record OwnerReq(Long ibId, String reason) {}

  public record DefaultParentReq(String customerNo, String reason) {}

  private final IbPromoService service;

  public AdminIbController(IbPromoService service) {
    this.service = service;
  }

  @GetMapping("/promo-codes")
  @RequiresPermission("IB-01")
  public Map<String, Object> codes(@RequestParam(required = false) Long ibId) {
    return Map.of("items", service.codes(ibId));
  }

  @PostMapping("/promo-codes")
  @RequiresPermission("IB-01")
  public Map<String, Object> create(@RequestBody CodeReq body, HttpServletRequest req) {
    if (body == null || body.ibId() == null) throw new app.crm.common.error.BizException(400, "IB_REQUIRED", "要选 IB");
    return service.createCode(AdminContext.of(req), body.ibId(), body.group());
  }

  @PostMapping("/promo-codes/{code}/disable")
  @RequiresPermission("IB-01")
  public Map<String, Object> disable(@PathVariable String code, HttpServletRequest req) {
    service.disable(AdminContext.of(req), code);
    return Map.of("ok", true);
  }

  @GetMapping("/accounts/{login}/owner")
  @RequiresPermission("IB-01")
  public Map<String, Object> owner(@PathVariable long login) {
    Map<String, Object> o = service.owner(login);
    return o == null ? Map.of("owner", Map.of()) : Map.of("owner", o);
  }

  @PostMapping("/accounts/{login}/owner")
  @RequiresPermission("IB-02")
  public Map<String, Object> assign(@PathVariable long login, @RequestBody OwnerReq body, HttpServletRequest req) {
    if (body == null || body.ibId() == null) throw new app.crm.common.error.BizException(400, "IB_REQUIRED", "要选 IB");
    return service.assignOwner(AdminContext.of(req), login, body.ibId(), body.reason());
  }

  @GetMapping("/accounts")
  @RequiresPermission("IB-01")
  public Map<String, Object> accounts(@RequestParam long ibId) {
    return Map.of("items", service.accountsOf(ibId));
  }

  @GetMapping("/default-parent")
  @RequiresPermission("IB-01")
  public Map<String, Object> defaultParent() {
    return Map.of("customerNo", service.defaultParent());
  }

  @PostMapping("/default-parent")
  @RequiresPermission("IB-02")
  public Map<String, Object> setDefaultParent(@RequestBody DefaultParentReq body, HttpServletRequest req) {
    service.setDefaultParent(AdminContext.of(req), body == null ? null : body.customerNo(), body == null ? null : body.reason());
    return Map.of("ok", true);
  }
}
