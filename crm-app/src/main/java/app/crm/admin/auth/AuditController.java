package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.AuditQuery;
import app.crm.common.web.Paging;
import app.crm.common.web.Paging.Page;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计日志（后台·系统·审计日志 L12；说明书 33 的 SJ-6、SJ-8；第 1 批 D3a）。要 XT-08；只有查询，没有改、删、导出（SJ-6、XQ-3）。
 * 数据范围由 {@link AuditQuery} 强制加：超管看全部，别人只看"资金"类。
 */
@RestController
@RequiresPermission("XT-08")
class AuditController {
  private final AuditQuery query;

  AuditController(AuditQuery query) {
    this.query = query;
  }

  private static AuditQuery.Viewer viewer(HttpServletRequest req) {
    return new AuditQuery.Viewer(AdminContext.of(req).superAdmin());
  }

  @GetMapping("/api/admin/audit")
  Page<Map<String, Object>> list(@RequestParam(required = false) String category, @RequestParam(required = false) String actor,
      @RequestParam(required = false) String objectType, @RequestParam(required = false) String objectId, @RequestParam(required = false) String action,
      @RequestParam(required = false) String highRisk, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) String q, @RequestParam(required = false) String sort, @RequestParam(required = false) Integer page,
      @RequestParam(required = false) Integer size, @RequestParam(required = false) Long asOf, HttpServletRequest req) {
    return query.list(viewer(req), new AuditQuery.Filter(category, actor, objectType, objectId, action, highRisk, span, from, to, q, sort),
        Paging.of(page, size, asOf));
  }

  @GetMapping("/api/admin/audit/options")
  Map<String, Object> options(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, HttpServletRequest req) {
    return query.options(viewer(req), span, from, to);
  }
}
