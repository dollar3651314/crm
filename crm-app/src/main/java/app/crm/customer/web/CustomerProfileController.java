package app.crm.customer.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.DataScoped;
import app.crm.admin.api.RequiresPermission;
import app.crm.customer.internal.CustomerProfileService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台客户档案（B2-5）：列表 / 档案 / 标签 / 跟进 / 分配 / 离职交接。数据范围在服务里按角色 data_scope 过滤。
 */
@RestController
@RequestMapping("/api/admin/customers")
public class CustomerProfileController {
  /** expectedSales：客户 id → 页面上看到的改前销售（null = 待分配池）；有就按它核对，变了回 409 SALES_CHANGED（AC-12-60） */
  public record AssignReq(List<Long> customerIds, Long salesId, String reason, Map<Long, Long> expectedSales) {}

  public record FollowUpReq(String content) {}

  public record TagReq(List<Long> tagIds) {}

  public record HandoverReq(Long fromStaff, Long toStaff, String reason) {}

  private final CustomerProfileService service;
  private final app.crm.common.audit.AuditQuery auditQuery;
  private final app.crm.customer.internal.CustomerSummaryService summaryService;

  public CustomerProfileController(CustomerProfileService service, app.crm.common.audit.AuditQuery auditQuery,
      app.crm.customer.internal.CustomerSummaryService summaryService) {
    this.service = service;
    this.auditQuery = auditQuery;
    this.summaryService = summaryService;
  }

  @GetMapping
  @RequiresPermission("KH-01")
  @DataScoped
  public app.crm.common.web.Paging.Page<Map<String, Object>> list(@RequestParam(required = false) String q, @RequestParam(required = false) String status,
      @RequestParam(required = false) Long tagId, @RequestParam(required = false) Boolean hasFollowUp,
      @RequestParam(required = false) Long salesId, @RequestParam(required = false) Boolean unassigned,
      @RequestParam(required = false) Boolean verified, @RequestParam(required = false) String span, @RequestParam(required = false) String from,
      @RequestParam(required = false) String to, @RequestParam(required = false) Integer size, @RequestParam(required = false) String after,
      @RequestParam(required = false) String source, @RequestParam(required = false) String country, @RequestParam(required = false) String parentIb,
      @RequestParam(required = false) Boolean badPromo,
      HttpServletRequest req) {
    return service.list(AdminContext.of(req), q, status, tagId, hasFollowUp, salesId, unassigned, verified, span, from, to,
        new CustomerProfileService.MoreFilter(source, country, parentIb, badPromo), size, after);
  }

  /**
   * 分配、交接、按销售筛选用的销售下拉（后台第 2 批页面加；人数有限，不分页）。
   * {@code dstFreeze}：现在是不是夏令时结束那一小时（S-Q32），是的话页面把分配 / 改销售 / 交接的确认按钮置灰（后端同样拒绝）。
   */
  @GetMapping("/sales-options")
  @RequiresPermission("KH-01")
  public Map<String, Object> salesOptions() {
    return Map.of("items", service.salesOptions(), "dstFreeze", service.dstFreeze());
  }

  /** 离职交接的核对清单（AC-12-54）：名下客户数；IB 数、未完成跟进数库里还没有，回 null */
  @GetMapping("/handover-preview")
  @RequiresPermission("XS-07")
  @app.crm.admin.api.NoDataScope("交接核对清单：按离职销售统计人数，只回数字")
  public Map<String, Object> handoverPreview(@RequestParam long fromStaff) {
    return service.handoverPreview(fromStaff);
  }

  @GetMapping("/tags")
  @RequiresPermission("KH-01")
  @app.crm.admin.api.NoDataScope("客户标签目录：后台维护的固定小目录，不按客户数据范围")
  public app.crm.common.web.Paging.Page<Map<String, Object>> tags(@RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after) {
    var all = service.tags();
    return new app.crm.common.web.Paging.Page<>(all, all.size(), all.size(), null, Map.of());
  }

  @GetMapping("/{id}")
  @RequiresPermission("KH-01")
  public Map<String, Object> detail(@PathVariable long id, HttpServletRequest req) {
    return service.detail(AdminContext.of(req), id);
  }

  /** 界面改版 PR2：档案的累计出金、MT5 净值、风险与限制（{@link app.crm.customer.internal.CustomerSummaryService}）；范围外的客户 404 并记越权审计 */
  @GetMapping("/{id}/summary")
  @RequiresPermission("KH-01")
  @DataScoped
  public Map<String, Object> summary(@PathVariable long id, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    service.checkVisible(ctx, id, "GET /api/admin/customers/{id}/summary");
    return summaryService.summary(ctx, id);
  }

  @GetMapping("/{id}/follow-ups")
  @RequiresPermission("KH-01")
  public Map<String, Object> followUps(@PathVariable long id, HttpServletRequest req) {
    service.checkVisible(AdminContext.of(req), id, "GET /api/admin/customers/{id}/follow-ups");
    return Map.of("items", service.followUps(id));
  }

  /** B6-11a 客户档案"登录记录"块（KH-08；数据范围外 404 并记越权） */
  @GetMapping("/{id}/login-logs")
  @RequiresPermission("KH-08")
  @DataScoped
  public app.crm.common.web.Paging.Page<Map<String, Object>> loginLogs(@PathVariable long id, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, HttpServletRequest req) {
    app.crm.common.web.Paging p = app.crm.common.web.Paging.of(size, after);
    service.checkVisible(AdminContext.of(req), id, "GET /api/admin/customers/{id}/login-logs");
    return service.loginLogs(id, p);
  }

  /** B6-11a 客户档案"操作记录"块（KH-09；这位客户相关的审计和资金流水，数据范围外 404 并记越权） */
  @GetMapping("/{id}/activity")
  @RequiresPermission("KH-09")
  @DataScoped
  public app.crm.common.web.Paging.Page<Map<String, Object>> activity(@PathVariable long id, @RequestParam(required = false) Integer size,
      @RequestParam(required = false) String after, HttpServletRequest req) {
    app.crm.common.web.Paging p = app.crm.common.web.Paging.of(size, after);
    service.checkVisible(AdminContext.of(req), id, "GET /api/admin/customers/{id}/activity");
    AdminContext ctx = AdminContext.of(req);
    return auditQuery.forCustomer(id, ctx.has("KH-05"), p);
  }

  @PostMapping("/{id}/follow-ups")
  @RequiresPermission("XS-02")
  public Map<String, Object> addFollowUp(@PathVariable long id, @RequestBody FollowUpReq body, HttpServletRequest req) {
    service.addFollowUp(AdminContext.of(req), id, body == null ? null : body.content());
    return Map.of("ok", true);
  }

  @PostMapping("/{id}/tags")
  @RequiresPermission("KH-11")
  public Map<String, Object> addTags(@PathVariable long id, @RequestBody TagReq body, HttpServletRequest req) {
    service.addTag(AdminContext.of(req), id, body == null || body.tagIds() == null ? List.of() : body.tagIds());
    return Map.of("ok", true);
  }

  @DeleteMapping("/{id}/tags/{tagId}")
  @RequiresPermission("KH-11")
  public Map<String, Object> removeTag(@PathVariable long id, @PathVariable long tagId, HttpServletRequest req) {
    service.removeTag(AdminContext.of(req), id, tagId);
    return Map.of("ok", true);
  }

  @PostMapping("/assign")
  @RequiresPermission("XS-04")
  public Map<String, Object> assign(@RequestBody AssignReq body, HttpServletRequest req) {
    return service.assign(AdminContext.of(req), body == null ? null : body.customerIds(), body == null ? null : body.salesId(),
        body == null ? null : body.reason(), body == null ? null : body.expectedSales());
  }

  @PostMapping("/handover")
  @RequiresPermission("XS-07")
  public Map<String, Object> handover(@RequestBody HandoverReq body, HttpServletRequest req) {
    if (body == null || body.fromStaff() == null || body.toStaff() == null) {
      throw new app.crm.common.error.BizException(400, "STAFF_REQUIRED", "要选交接双方");
    }
    return service.handover(AdminContext.of(req), body.fromStaff(), body.toStaff(), body.reason());
  }
}
