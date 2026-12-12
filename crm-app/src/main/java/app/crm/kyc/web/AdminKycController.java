package app.crm.kyc.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.ApprovalDecisions;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import app.crm.common.text.SafeText;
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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台认证审核（说明书 02.6；流程 ⑯）。领取、通过走通用的审批接口（所以 K2 能看见"K1 审核中"，AC-02-05）；
 * 驳回要带逐项原因，走这里：{@link #reject} 交审批中心按 客户行 → 认证单 → 审批单 锁好、核对完状态，锁好之后再写 {@code kyc_reject_item}、
 * 由处理器驳回，同一个事务（PR-③ 返工 🟡5：以前先写子表再锁单，并发驳回有死锁风险，也违反"业务单先锁"；锁顺序机器检查初跑后不再自己先锁一遍）。
 * <p>驳回和"通过"走同一条路径 {@link ApprovalDecisions}（后台的 ApprovalAdminService，PR #24 联合审查 🟡3）：以前这里用请求上下文自己拼审批人——
 * 没锁审批人（角色行 → 角色权限点 → 员工行，驳回前被禁用 / 降权照样能驳）、关联客户号传 null（自己的单也能驳）、
 * 领取过期时整个事务回滚（"放回待领取"没落库）、原因没查控制字符。现在事务由 ApprovalDecisions 开，这个类不加 {@code @Transactional}。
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
  private final ApprovalDecisions approvals;
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public AdminKycController(Kyc kyc, ApprovalDecisions approvals, JdbcTemplate jdbc, Clock clock) {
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
  public Map<String, Object> reject(@PathVariable long approvalId, @RequestBody RejectRequest body, HttpServletRequest req) {
    if (body == null || body.items() == null || body.items().isEmpty()) throw new BizException(400, "REJECT_ITEMS_REQUIRED", "请勾选要驳回的项");
    if (body.reason() != null && body.reason().codePointCount(0, body.reason().length()) > REASON_TEXT_MAX) {
      throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    }
    // 全局锁顺序：业务单（客户行 → 认证单）→ 审批单（第 2 轮 🟡2），由审批中心锁一次：
    // 以前这里先自己锁 客户行 → 认证单 → 审批单，再进审批中心又锁一遍（层序上是"审批单 → 客户行"），锁顺序机器检查初跑查出，Amos 2026-12-12 定改。
    // 现在：先不加锁核对是不是 KYC 单、逐项检查入参（不碰库），再交审批中心按顺序锁好、核对状态（已结束、撤回、挂起、不是自己领着的都在那里拒），
    // 锁好之后才写逐项原因（处理器 onRejected 再读它们），同一个事务
    Long applicationId = kycApplicationOf(approvalId);
    for (RejectItem i : body.items()) {
      // 每项都要写原因（AC-02-55）；原因码和补充说明都写；长度和 V9 列长一致（超长在入口 400，不撞库 500）
      if (i.item() == null || i.item().isBlank()) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不能为空");
      if (i.item().strip().length() > ITEM_MAX) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项太长");
      // 驳回项、原因代码会原样给客户看（门户认证页 rejectItems）：只许英文字母、数字、下划线（ID_FRONT、BLURRY 这类代码；PR #25 联合审查 🟡2）
      if (!code(i.item().strip())) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项只能是英文字母、数字、下划线");
      if (i.reasonCode() != null && i.reasonCode().strip().length() > REASON_CODE_MAX) throw new BizException(400, "REJECT_REASON_INVALID", "原因代码太长");
      if (i.reasonCode() != null && !i.reasonCode().isBlank() && !code(i.reasonCode().strip())) {
        throw new BizException(400, "REJECT_REASON_INVALID", "原因代码只能是英文字母、数字、下划线");
      }
      if (i.reasonText() != null && i.reasonText().codePointCount(0, i.reasonText().length()) > REASON_TEXT_MAX) {
        throw new BizException(400, "REJECT_REASON_INVALID", "补充说明最多 500 个字");
      }
      // 补充说明可以换行，别的和驳回原因同一套规则（控制字符、方向控制符、看不见的字、叠字）
      String bad = i.reasonText() == null ? null : SafeText.firstBad(i.reasonText().replace("\r\n", "\n").replace('\n', ' '));
      if (bad != null) {
        throw new BizException(400, "REJECT_REASON_INVALID", "补充说明不能有控制字符、方向控制符或看不见的字（发现 " + bad + "）", Map.<String, Object>of("char", bad));
      }
      if ((i.reasonCode() == null || i.reasonCode().isBlank()) && (i.reasonText() == null || i.reasonText().isBlank())) {
        throw new BizException(400, "REJECT_REASON_REQUIRED", "每项都要写原因");
      }
    }
    LocalDateTime now = ClockConfig.utc(clock);
    approvals.reject(AdminContext.of(req), approvalId, body.reason(), a -> {
      for (RejectItem i : body.items()) {
        jdbc.update("INSERT INTO kyc_reject_item (application_id, item, reason_code, reason_text, at_utc) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
            + " reason_code = VALUES(reason_code), reason_text = VALUES(reason_text), at_utc = VALUES(at_utc)", applicationId,
            i.item().strip().toUpperCase(Locale.ROOT), i.reasonCode(), i.reasonText(), now);
      }
    });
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

  /** 驳回项、原因代码：只许英文字母、数字、下划线（不用正则逐字判） */
  static boolean code(String v) {
    if (v.isEmpty()) return false;
    for (int k = 0; k < v.length(); k++) {
      char c = v.charAt(k);
      if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
    }
    return true;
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
}
