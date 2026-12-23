package app.crm.recon.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.recon.internal.RestoreOrphanService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：资金管理 › 恢复核对 ›「恢复后孤儿差异」块（第 7 批 B7-5，R-43-08；权限点 ZJ-06 同恢复核对页；登记在 adminEndpoints.json）。
 * 导入 TopUP 付款清单、比对到账；差异的领取、扣回、补单、标已处理照旧在差异页（B6-3）。
 */
@RestController
@RequestMapping("/api/admin/funds/restore-check/orphans")
public class AdminRestoreOrphanController {
  private final RestoreOrphanService service;

  public AdminRestoreOrphanController(RestoreOrphanService service) {
    this.service = service;
  }

  @GetMapping
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> page(HttpServletRequest req) {
    return service.page(AdminContext.of(req));
  }

  public record ImportReq(String fileName, String content) {}

  /** 导入 TopUP 后台导出的付款清单（CSV 原文，最大 2 MB；★ 导入记高危审计） */
  @PostMapping("/import")
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> importPayouts(@RequestBody(required = false) ImportReq body, HttpServletRequest req) {
    ImportReq b = body == null ? new ImportReq(null, null) : body;
    return service.importPayouts(AdminContext.of(req), b.fileName(), b.content());
  }

  /** 比对恢复点之后的 TopUP 到账（按天拉全部客户） */
  @PostMapping("/scan-arrivals")
  @RequiresPermission("ZJ-06")
  @DataScoped
  public Map<String, Object> scanArrivals(HttpServletRequest req) {
    return service.scanArrivals(AdminContext.of(req));
  }
}
