package app.crm.kyc.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.web.ClientIp;
import app.crm.kyc.api.Kyc;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台认证审核（说明书 02.6；流程 ⑯）。领取、通过走通用的审批接口（所以 K2 能看见"K1 审核中"，AC-02-05）；
 * 驳回要带逐项原因，走这里：{@link #reject} 先把原因写进 {@code kyc_reject_item}，再让审批中心驳回，同一个事务。
 * <p>看证件图要 KH-03（销售没有任何入口，MG-8）；撤销认证 KH-13；重置驳回次数 KH-04。
 */
@RestController
@RequestMapping("/api/admin/kyc")
public class AdminKycController {
  private final Kyc kyc;
  private final ApprovalCenter approvals;
  private final JdbcTemplate jdbc;

  public AdminKycController(Kyc kyc, ApprovalCenter approvals, JdbcTemplate jdbc) {
    this.kyc = kyc;
    this.approvals = approvals;
    this.jdbc = jdbc;
  }

  public record RejectItem(String item, String reasonCode, String reasonText) {}

  public record RejectRequest(List<RejectItem> items, String reason) {}

  @GetMapping("/{applicationId}")
  @RequiresPermission("SP-02")
  public Kyc.Review review(@PathVariable long applicationId) {
    return kyc.review(applicationId);
  }

  @PostMapping("/approvals/{approvalId}/reject")
  @RequiresPermission("SP-02")
  @Transactional
  public Map<String, Object> reject(@PathVariable long approvalId, @RequestBody RejectRequest body, HttpServletRequest req) {
    if (body == null || body.items() == null || body.items().isEmpty()) throw new BizException(400, "REJECT_ITEMS_REQUIRED", "请勾选要驳回的项");
    List<Long> ref = jdbc.query("SELECT CAST(ref_id AS UNSIGNED) FROM approval WHERE id = ? AND type = 'KYC'", (rs, i) -> rs.getLong(1), approvalId);
    if (ref.isEmpty()) throw new BizException(404, "NOT_FOUND", "没有这张认证单");
    long applicationId = ref.get(0);
    java.time.LocalDateTime now = app.crm.common.time.ClockConfig.utc(java.time.Clock.systemUTC());
    for (RejectItem i : body.items()) {
      // 每项都要写原因（AC-02-55）；原因码和补充说明都写
      if (i.item() == null || i.item().isBlank()) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不能为空");
      if ((i.reasonCode() == null || i.reasonCode().isBlank()) && (i.reasonText() == null || i.reasonText().isBlank())) {
        throw new BizException(400, "REJECT_REASON_REQUIRED", "每项都要写原因");
      }
      jdbc.update("INSERT INTO kyc_reject_item (application_id, item, reason_code, reason_text, at_utc) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
          + " reason_code = VALUES(reason_code), reason_text = VALUES(reason_text), at_utc = VALUES(at_utc)", applicationId, i.item().toUpperCase(java.util.Locale.ROOT),
          i.reasonCode(), i.reasonText(), now);
    }
    approvals.reject(reviewer(req), approvalId, body.reason());
    return Map.of("ok", true);
  }

  @GetMapping("/{applicationId}/doc/{docId}")
  @RequiresPermission("KH-03")
  public ResponseEntity<byte[]> doc(@PathVariable long applicationId, @PathVariable long docId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    byte[] bytes = kyc.openDoc(applicationId, docId, ctx.staffId(), ctx.name(), ClientIp.of(req));
    String type = jdbc.queryForObject("SELECT content_type FROM kyc_doc WHERE id = ?", String.class, docId);
    return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").contentType(MediaType.parseMediaType(type == null ? "application/octet-stream" : type))
        .body(bytes);
  }

  @PostMapping("/customers/{customerId}/revoke")
  @RequiresPermission("KH-13")
  public Map<String, Object> revoke(@PathVariable long customerId, @RequestBody Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    kyc.revoke(customerId, body.get("reason"), ctx.staffId(), ctx.name(), ClientIp.of(req));
    return Map.of("ok", true);
  }

  @PostMapping("/customers/{customerId}/reset-reject")
  @RequiresPermission("KH-04")
  public Map<String, Object> reset(@PathVariable long customerId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    kyc.resetRejectCount(customerId, ctx.staffId(), ctx.name(), ClientIp.of(req));
    return Map.of("ok", true);
  }

  /** 审批中心要的 Reviewer：员工号、名字、邮箱、超管、权限点、关联客户号、IP */
  private static Reviewer reviewer(HttpServletRequest req) {
    AdminContext c = AdminContext.of(req);
    return new Reviewer(c.staffId(), c.name(), c.email(), c.superAdmin(), c.perms(), null, ClientIp.of(req));
  }
}
