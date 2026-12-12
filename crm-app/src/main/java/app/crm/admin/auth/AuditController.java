package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.audit.AuditQuery;
import app.crm.common.web.Paging;
import app.crm.common.web.Paging.Page;
import app.crm.common.web.PerStaffGate;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计日志（后台·系统·审计日志 L12；说明书 33 的 SJ-6、SJ-8；第 1 批 D3a）。要 XT-08；只有查询，没有改、删、导出（SJ-6、XQ-3）。
 * 数据范围由 {@link AuditQuery} 强制加：超管看全部，别人只看"资金"类。
 * 每位员工的列表、筛选项各自同时只跑一个（{@link PerStaffGate}，PR #18 运维安全审查 🟢6）。
 */
@RestController
@RequiresPermission("XT-08")
class AuditController {
  private final AuditQuery query;
  private final PerStaffGate gate;

  AuditController(AuditQuery query, PerStaffGate gate) {
    this.query = query;
    this.gate = gate;
  }

  private static AuditQuery.Viewer viewer(HttpServletRequest req) {
    return new AuditQuery.Viewer(AdminContext.of(req).superAdmin());
  }

  @NoDataScope("审计日志按权限点隔离（XT-08、非超管只看资金类），不按客户归属")
  @GetMapping("/api/admin/audit")
  Page<Map<String, Object>> list(@RequestParam(required = false) String category, @RequestParam(required = false) String actor,
      @RequestParam(required = false) String objectType, @RequestParam(required = false) String objectId, @RequestParam(required = false) String action,
      @RequestParam(required = false) String highRisk, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to,
      @RequestParam(required = false) String q, @RequestParam(required = false) String sort, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, HttpServletRequest req) {
    var f = new AuditQuery.Filter(category, actor, objectType, objectId, action, highRisk, span, from, to, q, sort);
    Paging p = Paging.of(size, after);
    return gate.run(AdminContext.of(req).staffId(), "audit", () -> query.list(viewer(req), f, p));
  }

  @GetMapping("/api/admin/audit/options")
  Map<String, Object> options(@RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, HttpServletRequest req) {
    return gate.run(AdminContext.of(req).staffId(), "audit-options", () -> query.options(viewer(req), span, from, to));
  }
}
