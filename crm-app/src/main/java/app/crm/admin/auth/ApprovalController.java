package app.crm.admin.auth;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.NoDataScope;
import app.crm.admin.api.RequiresPermission;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.guard.ProductionGuard;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 审批中心（说明书 16，原型 approvals / approval 两页；第 1 批 D2）。都要 SP-01（审批中心查看）；审哪种类型另看类型的审核权限点（在服务里锁住操作人后判）。
 * 测试类型的接口（新建测试单、加 / 解除挂起）只在非生产：生产直接 404（另外生产没有测试类型的处理器、ApprovalCenter 也拒，三道）。
 */
@RestController
@RequiresPermission(Reviewer.VIEW_PERM)
class ApprovalController {
  record IdsReq(List<Long> ids) {}

  record RejectReq(String reason) {}

  /** 通过时的说明（B5-4 提佣红条必填；其余类型可不带请求体） */
  record ApproveReq(String note) {}

  /** deadlineMinutes 收原样的 JSON：只认整数（1440.5、"180" 这类不让 Jackson 悄悄转成整数） */
  record TestCreateReq(String summary, Boolean failOnApprove, JsonNode deadlineMinutes) {}

  record SuspendReq(String reason) {}

  private final ApprovalAdminService svc;
  private final boolean production;

  ApprovalController(ApprovalAdminService svc, Environment env) {
    this.svc = svc;
    this.production = ProductionGuard.isProduction(env);
  }

  @NoDataScope("现在只按审批类型的权限点（SP-0x）过滤；带客户的单（KYC）按客户归属过滤（R-31-02、TZ-9）还没做，"
      + "等数据范围接客户的批次改成 @DataScoped（项目索引第 9 节待办）")
  @GetMapping("/api/admin/approvals")
  Map<String, Object> list(@RequestParam(defaultValue = "mine") String tab, @RequestParam(required = false) String span,
      @RequestParam(required = false) String from, @RequestParam(required = false) String to, HttpServletRequest req) {
    if (!"mine".equals(tab) && !"all".equals(tab)) throw new BizException(400, "BAD_TAB", "tab 只能是 mine 或 all");
    return svc.list(AdminContext.of(req), "mine".equals(tab), span, from, to);
  }

  @GetMapping("/api/admin/approvals/badge")
  Map<String, Object> badge(HttpServletRequest req) {
    return svc.badge(AdminContext.of(req));
  }

  @GetMapping("/api/admin/approvals/{id}")
  Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return svc.detail(AdminContext.of(req), id);
  }

  @PostMapping("/api/admin/approvals/{id}/claim")
  Map<String, Object> claim(@PathVariable long id, HttpServletRequest req) {
    return Map.of("claimed", svc.claim(AdminContext.of(req), id));
  }

  @PostMapping("/api/admin/approvals/claim-batch")
  Map<String, Object> claimBatch(@RequestBody IdsReq r, HttpServletRequest req) {
    return svc.claimBatch(AdminContext.of(req), r.ids());
  }

  @PostMapping("/api/admin/approvals/{id}/release")
  Map<String, Object> release(@PathVariable long id, HttpServletRequest req) {
    svc.release(AdminContext.of(req), id);
    return Map.of("ok", true);
  }

  @PostMapping("/api/admin/approvals/{id}/approve")
  Map<String, Object> approve(@PathVariable long id, @RequestBody(required = false) ApproveReq r, HttpServletRequest req) {
    svc.approve(AdminContext.of(req), id, r == null ? null : r.note());
    return Map.of("ok", true);
  }

  @PostMapping("/api/admin/approvals/{id}/reject")
  Map<String, Object> reject(@PathVariable long id, @RequestBody RejectReq r, HttpServletRequest req) {
    svc.reject(AdminContext.of(req), id, r.reason());
    return Map.of("ok", true);
  }

  @PostMapping("/api/admin/approvals/{id}/withdraw")
  Map<String, Object> withdraw(@PathVariable long id, HttpServletRequest req) {
    svc.withdraw(AdminContext.of(req), id);
    return Map.of("ok", true);
  }

  private void nonProdOnly() {
    if (production) throw new BizException(404, "HTTP_404", "没有这个接口");
  }

  /** 没传 / null → 空（按类型配置）；只收 JSON 整数，别的（小数、字符串、数组、超出 int）→ 400 BAD_DEADLINE；是不是那三个值由 ApprovalCenter 判 */
  static Integer deadlineMinutes(JsonNode n) {
    if (n == null || n.isNull() || n.isMissingNode()) return null;
    if (!n.isIntegralNumber() || !n.canConvertToInt()) throw new BizException(400, "BAD_DEADLINE", "截止时间只能选 24 小时后、3 小时后、1 小时前已超时");
    return n.intValue();
  }

  @PostMapping("/api/admin/approvals/test")
  Map<String, Object> createTest(@RequestBody TestCreateReq r, HttpServletRequest req) {
    nonProdOnly();
    return Map.of("id", svc.createTest(AdminContext.of(req), r.summary(), Boolean.TRUE.equals(r.failOnApprove()), deadlineMinutes(r.deadlineMinutes())));
  }

  @PostMapping("/api/admin/approvals/{id}/test-suspend")
  Map<String, Object> suspend(@PathVariable long id, @RequestBody SuspendReq r, HttpServletRequest req) {
    nonProdOnly();
    return Map.of("suspendId", svc.suspendTest(AdminContext.of(req), id, r.reason()));
  }

  @PostMapping("/api/admin/approvals/{id}/test-unsuspend/{suspendId}")
  Map<String, Object> unsuspend(@PathVariable long id, @PathVariable long suspendId, HttpServletRequest req) {
    nonProdOnly();
    return Map.of("left", svc.unsuspendTest(AdminContext.of(req), id, suspendId));
  }
}
