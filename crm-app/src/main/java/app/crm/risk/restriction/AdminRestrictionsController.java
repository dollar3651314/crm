package app.crm.risk.restriction;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 后台：限制列表（B4-2 实现；B4-1 先留只读空页，保证接口登记和路径契约稳定）。 */
@RestController
@RequestMapping("/api/admin/risk/restrictions")
public class AdminRestrictionsController {
  @GetMapping
  @RequiresPermission("FK-02")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@org.springframework.web.bind.annotation.RequestParam(required = false) Integer size, @org.springframework.web.bind.annotation.RequestParam(required = false) String after) {
    return new Paging.Page<>(List.of(), 0, 10, null, Map.of());
  }
}
