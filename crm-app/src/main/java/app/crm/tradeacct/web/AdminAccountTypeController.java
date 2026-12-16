package app.crm.tradeacct.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import app.crm.tradeacct.internal.AccountTypeService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 后台账号类型（🔴B）：超管 XT-02 维护，★审计。 */
@RestController
@RequestMapping("/api/admin/mt/account-types")
public class AdminAccountTypeController {
  public record SaveReq(String nameZh, String nameEn, String group, List<Integer> tiers, Boolean visible, Integer sort, String reason) {}

  private final AccountTypeService service;

  public AdminAccountTypeController(AccountTypeService service) {
    this.service = service;
  }

  @NoDataScope("账号类型：平台级配置，不按客户数据范围")
  @GetMapping
  @RequiresPermission("MT-01")
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    var all = service.list(false).stream().map(service::view).toList();
    return new Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @PostMapping("/{code}")
  @RequiresPermission("XT-02")
  public Map<String, Object> save(@PathVariable String code, @RequestBody SaveReq b, HttpServletRequest req) {
    return service.save(AdminContext.of(req), code, b.nameZh(), b.nameEn(), b.group(), b.tiers(), b.visible(), b.sort(), b.reason());
  }
}
