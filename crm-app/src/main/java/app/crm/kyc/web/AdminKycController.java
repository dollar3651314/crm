package app.crm.kyc.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.RequiresPermission;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.ClientIp;
import app.crm.kyc.api.Kyc;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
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
 * 驳回要带逐项原因，走这里：{@link #reject} 先锁审批单、再写 {@code kyc_reject_item}、最后让审批中心驳回，同一个事务
 * （PR-③ 返工 🟡5：以前先写子表再锁单，并发驳回有死锁风险，也违反"业务单先锁"）。
 * <p>看证件图要 KH-03（销售没有任何入口，MG-8）；撤销认证 KH-13；重置驳回次数 KH-04。
 * <p>时间一律用注入的 {@link Clock}（以前用 {@code Clock.systemUTC()}，用例拨不了表）。
 */
@RestController
@RequestMapping("/api/admin/kyc")
public class AdminKycController {
  static final int ITEM_MAX = 32;
  static final int REASON_CODE_MAX = 32;
  static final int REASON_TEXT_MAX = 500;

  private final Kyc kyc;
  private final ApprovalCenter approvals;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public AdminKycController(Kyc kyc, ApprovalCenter approvals, JdbcTemplate jdbc, Clock clock) {
    this.kyc = kyc;
    this.approvals = approvals;
    this.jdbc = jdbc;
    this.clock = clock;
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
    if (body.reason() != null && body.reason().codePointCount(0, body.reason().length()) > REASON_TEXT_MAX) {
      throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    }
    // 全局锁顺序：业务单（客户行 → 认证单）→ 审批单（第 2 轮 🟡2）。以前先锁审批单再由审批中心锁认证单、再改客户，
    // 和"通过"（审批中心：业务单 → 审批单）、"重置驳回次数"（客户 → 认证单）方向相反，会死锁。
    // 先不加锁看一眼是哪张认证单（审批单的类型、ref_id 建好就不变），按顺序锁上之后再核对状态
    Long applicationId = kycApplicationOf(approvalId);
    kyc.lockForReview(applicationId);
    List<java.util.Map<String, Object>> rows = jdbc.queryForList("SELECT a.status, a.type FROM approval a WHERE a.id = ? FOR UPDATE OF a", approvalId);
    String status = String.valueOf(rows.get(0).get("status"));
    if (!"PENDING".equals(status) && !"CLAIMED".equals(status) && !"SUSPENDED".equals(status)) {
      throw new BizException(409, "APPROVAL_ALREADY_DECIDED", "这张审批单已经处理过了");
    }
    LocalDateTime now = ClockConfig.utc(clock);
    for (RejectItem i : body.items()) {
      // 每项都要写原因（AC-02-55）；原因码和补充说明都写；长度和 V9 列长一致（超长在入口 400，不撞库 500）
      if (i.item() == null || i.item().isBlank()) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不能为空");
      if (i.item().strip().length() > ITEM_MAX) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项太长");
      if (i.reasonCode() != null && i.reasonCode().strip().length() > REASON_CODE_MAX) throw new BizException(400, "REJECT_REASON_INVALID", "原因代码太长");
      if (i.reasonText() != null && i.reasonText().codePointCount(0, i.reasonText().length()) > REASON_TEXT_MAX) {
        throw new BizException(400, "REJECT_REASON_INVALID", "补充说明最多 500 个字");
      }
      if ((i.reasonCode() == null || i.reasonCode().isBlank()) && (i.reasonText() == null || i.reasonText().isBlank())) {
        throw new BizException(400, "REJECT_REASON_REQUIRED", "每项都要写原因");
      }
      jdbc.update("INSERT INTO kyc_reject_item (application_id, item, reason_code, reason_text, at_utc) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
          + " reason_code = VALUES(reason_code), reason_text = VALUES(reason_text), at_utc = VALUES(at_utc)", applicationId,
          i.item().strip().toUpperCase(Locale.ROOT), i.reasonCode(), i.reasonText(), now);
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
    // 浏览器不能嗅探、不能直接显示成页面；一律当附件下载（PR-③ 返工 🟡3）
    return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").header("X-Content-Type-Options", "nosniff")
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kyc-doc-" + docId + "\"")
        .contentType(MediaType.parseMediaType(type == null ? "application/octet-stream" : type)).body(bytes);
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

  /** 这张审批单对应的认证单号；不是 KYC 的单、没有这张单都 404（不加锁） */
  private Long kycApplicationOf(long approvalId) {
    List<java.util.Map<String, Object>> rows = jdbc.queryForList("SELECT type, ref_id FROM approval WHERE id = ?", approvalId);
    if (rows.isEmpty() || !"KYC".equals(rows.get(0).get("type"))) throw new BizException(404, "NOT_FOUND", "没有这张认证单");
    try {
      return Long.parseLong(String.valueOf(rows.get(0).get("ref_id")));
    } catch (NumberFormatException e) {
      throw new BizException(404, "NOT_FOUND", "没有这张认证单");
    }
  }

  /** 审批中心要的 Reviewer：员工号、名字、邮箱、超管、权限点、关联客户号、IP */
  private static Reviewer reviewer(HttpServletRequest req) {
    AdminContext c = AdminContext.of(req);
    return new Reviewer(c.staffId(), c.name(), c.email(), c.superAdmin(), c.perms(), null, ClientIp.of(req));
  }
}
