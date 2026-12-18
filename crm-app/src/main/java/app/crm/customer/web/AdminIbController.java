package app.crm.customer.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.customer.internal.IbPromoService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import app.crm.common.web.Paging;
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
  /** 新上级：{@code ib} 写 IB 的客户号或推广码（PR #43 审查 🟡：页面不再要人手填 ib_node 内部 id）；{@code ibId} 留给旧调用 */
  public record OwnerReq(Long ibId, String ib, String reason) {}

  public record DefaultParentReq(String customerNo, String reason) {}

  private final IbPromoService service;

  public AdminIbController(IbPromoService service) {
    this.service = service;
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
    if (body == null || (body.ibId() == null && (body.ib() == null || body.ib().isBlank()))) {
      throw new app.crm.common.error.BizException(400, "IB_REQUIRED", "要填新上级 IB 的客户号或推广码");
    }
    long ibId = body.ib() != null && !body.ib().isBlank() ? service.resolveIb(body.ib()) : body.ibId();
    return service.assignOwner(AdminContext.of(req), login, ibId, body.reason());
  }

  @NoDataScope("IB 名下账号：按 IB 查，IB 由参数指定")
  @GetMapping("/accounts")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> accounts(@RequestParam long ibId, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    var all = service.accountsOf(ibId);
    return new Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @NoDataScope("默认上级：单个系统参数")
  @GetMapping("/default-parent")
  @RequiresPermission("IB-01")
  public Paging.Page<Map<String, Object>> defaultParent(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    // 库里存的是客户 id（setDefaultParent 按客户号查到 id 再存）；原来把 id 当 customerNo 回，后台第 2 批页面改成两样都给
    Map<String, Object> item = service.defaultParentItem();
    return new Paging.Page<>(List.of(item), 1, 1, null, Map.of());
  }

  @PostMapping("/default-parent")
  @RequiresPermission("XT-03")
  public Map<String, Object> setDefaultParent(@RequestBody DefaultParentReq body, HttpServletRequest req) {
    service.setDefaultParent(AdminContext.of(req), body == null ? null : body.customerNo(), body == null ? null : body.reason());
    return Map.of("ok", true);
  }
}
