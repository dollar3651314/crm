package app.crm.funds.adjustment;

import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.web.Paging;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 后台：调账单列表（B4-3 实现；B4-1 先留只读空页，保证接口登记和路径契约稳定）。 */
@RestController
@RequestMapping("/api/admin/funds/adjustments")
public class AdminAdjustmentsController {
  @GetMapping
  @RequiresPermission("ZJ-07")
  @DataScoped
  public Paging.Page<Map<String, Object>> list(@org.springframework.web.bind.annotation.RequestParam(required = false) Integer size, @org.springframework.web.bind.annotation.RequestParam(required = false) String after) {
    return new Paging.Page<>(List.of(), 0, 10, null, Map.of());
  }
}
