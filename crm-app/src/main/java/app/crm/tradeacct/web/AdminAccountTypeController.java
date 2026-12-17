package app.crm.tradeacct.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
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
  // #46 偏离第 2 条：账户类型挪到 设置 › 账户类型（原型），看和改都按 XT-02"账户类型（含杠杆档位）"，和设置菜单对齐（以前看要 MT-01）
  @RequiresPermission("XT-02")
  public Paging.Page<Map<String, Object>> list(@RequestParam(required = false) Integer size, @RequestParam(required = false) String after) {
    int sz = size == null ? Paging.DEFAULT_SIZE : size;
    if (!Paging.SIZES.contains(sz)) throw new BizException(400, "BAD_PAGE", "每页只能是 10、20、50 条");
    // 类型就几种（平台配置），按 排序号、类型码 排好在内存里翻页：after = 上一页最后一个类型码；对不上的游标 400
    var all = service.list(false).stream().map(service::view).toList();
    int from = 0;
    if (after != null && !after.isBlank()) {
      String code = after.strip();
      int at = -1;
      for (int i = 0; i < all.size(); i++) if (code.equals(all.get(i).get("code"))) at = i;
      if (at < 0) throw new BizException(400, "BAD_PAGE", "翻页位置不合法");
      from = at + 1;
    }
    List<Map<String, Object>> items = all.subList(from, Math.min(all.size(), from + sz));
    String next = from + sz < all.size() && !items.isEmpty() ? String.valueOf(items.get(items.size() - 1).get("code")) : null;
    return new Paging.Page<>(items, all.size(), sz, next, Map.of());
  }

  @PostMapping("/{code}")
  @RequiresPermission("XT-02")
  public Map<String, Object> save(@PathVariable String code, @RequestBody SaveReq b, HttpServletRequest req) {
    return service.save(AdminContext.of(req), code, b.nameZh(), b.nameEn(), b.group(), b.tiers(), b.visible(), b.sort(), b.reason());
  }
}
