package app.crm.kyc.web;

import app.crm.admin.api.AdminContext;
import app.crm.admin.api.ApprovalDecisions;
import app.crm.admin.api.RequiresPermission;
import app.crm.common.error.BizException;
import app.crm.common.text.SafeText;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.ClientIp;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.api.KycReject;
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
  public Kyc.Review review(@PathVariable long applicationId, HttpServletRequest req) {
    // 审批中心 KYC 单的详情（crm-scope-fix#1）：认证单的客户不在看的人的数据范围里，和没有这张单一样 404
    if (!applicationInScope(AdminContext.of(req), applicationId)) throw new BizException(404, "KYC_NOT_FOUND", "没有这张认证单");
    return kyc.review(applicationId);
  }

  @PostMapping("/approvals/{approvalId}/reject")
  @RequiresPermission("SP-02")
  public Map<String, Object> reject(@PathVariable long approvalId, @RequestBody RejectRequest body, HttpServletRequest req) {
    if (body == null || body.items() == null || body.items().isEmpty()) throw new BizException(400, "REJECT_ITEMS_REQUIRED", "请勾选要驳回的项");
    // 全局锁顺序：业务单（客户行 → 认证单）→ 审批单（第 2 轮 🟡2），由审批中心锁一次：
    // 以前这里先自己锁 客户行 → 认证单 → 审批单，再进审批中心又锁一遍（层序上是"审批单 → 客户行"），锁顺序机器检查初跑查出，Amos 2026-12-12 定改。
    // 现在：先不加锁核对是不是 KYC 单、逐项检查入参（证件类型建单后不变，不加锁读），再交审批中心按顺序锁好、核对状态（已结束、撤回、挂起、不是自己领着的都在那里拒），
    // 锁好之后才写逐项原因（处理器 onRejected 再读它们），同一个事务
    Long applicationId = kycApplicationOf(approvalId);
    // crm-scope-fix#1（#278 审查 🔴1）：逐项检查之前先按认证单的客户核数据范围——逐项检查要读证件类型，先查会让范围外的人用 400 / 404 的区别
    // 探出单子存不存在、证件类型是什么；范围外和"没有这张认证单"一字不差
    if (!applicationInScope(AdminContext.of(req), applicationId)) throw new BizException(404, "NOT_FOUND", "没有这张认证单");
    String docType = jdbc.queryForObject("SELECT doc_type FROM kyc_application WHERE id = ?", String.class, applicationId);
    List<String> allowed = KycReject.itemsFor(docType);
    List<KycReject.Entry> entries = new java.util.ArrayList<>();
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (RejectItem i : body.items()) {
      if (i == null) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不能为空");
      // 驳回项、原因码只认 KycReject 的清单（B2）：先查只有英文字母、数字、下划线再转大写（土耳其 ı、全角字母这类转大写后会"变成"清单里的码，先拦）
      String item = i.item() == null ? "" : i.item().strip();
      if (item.length() > ITEM_MAX || !code(item)) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不在清单里，请刷新页面");
      item = item.toUpperCase(Locale.ROOT);
      if (!allowed.contains(item)) throw new BizException(400, "REJECT_ITEM_INVALID", "驳回项不在清单里，请刷新页面", Map.<String, Object>of("item", item));
      // 同一项写两次：以前后一条悄悄盖掉前一条
      if (!seen.add(item)) throw new BizException(400, "REJECT_ITEM_INVALID", "同一项只能驳回一次", Map.<String, Object>of("item", item));
      // 每项都要选原因码（AC-02-55；以前码可空，kyc_reject_item.reason_code NOT NULL，只写说明会 500）
      String reason = i.reasonCode() == null ? "" : i.reasonCode().strip();
      if (reason.isEmpty()) throw new BizException(400, "REJECT_REASON_REQUIRED", "每项都要选原因", Map.<String, Object>of("item", item));
      if (reason.length() > REASON_CODE_MAX || !code(reason)) throw new BizException(400, "REJECT_REASON_INVALID", "原因不在清单里，请刷新页面");
      reason = reason.toUpperCase(Locale.ROOT);
      if (!KycReject.isReason(reason)) throw new BizException(400, "REJECT_REASON_INVALID", "原因不在清单里，请刷新页面", Map.<String, Object>of("reason", reason));
      String text = i.reasonText() == null || i.reasonText().isBlank() ? null : i.reasonText().strip();
      if (KycReject.OTHER.equals(reason) && text == null) {
        throw new BizException(400, "REJECT_REASON_REQUIRED", "选了\"其他\"要写补充说明", Map.<String, Object>of("item", item));
      }
      if (text != null && text.codePointCount(0, text.length()) > REASON_TEXT_MAX) {
        throw new BizException(400, "REJECT_REASON_INVALID", "补充说明最多 500 个字", Map.<String, Object>of("max", REASON_TEXT_MAX));
      }
      // 补充说明可以换行，别的和驳回原因同一套规则（控制字符、方向控制符、看不见的字、叠字）
      String bad = text == null ? null : SafeText.firstBad(text.replace("\r\n", "\n").replace('\n', ' '));
      if (bad != null) {
        throw new BizException(400, "REJECT_REASON_INVALID", "补充说明不能有控制字符、方向控制符或看不见的字（发现 " + bad + "）", Map.<String, Object>of("char", bad));
      }
      entries.add(new KycReject.Entry(item, reason, text));
    }
    LocalDateTime now = ClockConfig.utc(clock);
    // 总原因由后端生成（B2，前端不拼；请求里的 reason 不再用）：审批单上记中文"项：原因"，补充说明在 kyc_reject_item 里
    approvals.reject(AdminContext.of(req), approvalId, KycReject.summary(entries, "zh", false), a -> {
      for (KycReject.Entry e : entries) {
        jdbc.update("INSERT INTO kyc_reject_item (application_id, item, reason_code, reason_text, at_utc) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
            + " reason_code = VALUES(reason_code), reason_text = VALUES(reason_text), at_utc = VALUES(at_utc)", applicationId, e.item(), e.reasonCode(),
            e.reasonText(), now);
      }
    });
    return Map.of("ok", true);
  }

  @GetMapping("/{applicationId}/doc/{docId}")
  @RequiresPermission("KH-03")
  public ResponseEntity<byte[]> doc(@PathVariable long applicationId, @PathVariable long docId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    // crm-scope-fix#1：范围外的认证单和没有这个文件一样 404，在解密、记"查看证件"审计之前拦
    if (!applicationInScope(ctx, applicationId)) throw new BizException(404, "DOC_NOT_FOUND", "没有这个文件");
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
    inScope(ctx, customerId); // crm-scope-fix#1（B6-11b ④）：范围外和不存在一样 404，什么都不改
    kyc.revoke(customerId, body.get("reason"), ctx.staffId(), ctx.name(), ClientIp.of(req));
    return Map.of("ok", true);
  }

  @PostMapping("/customers/{customerId}/reset-reject")
  @RequiresPermission("KH-04")
  public Map<String, Object> reset(@PathVariable long customerId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    inScope(ctx, customerId); // crm-scope-fix#1：同撤销认证
    kyc.resetRejectCount(customerId, ctx.staffId(), ctx.name(), ClientIp.of(req));
    return Map.of("ok", true);
  }

  /**
   * 客户档案的"个人资料 / KYC"块（后台第 2 批档案缺口；KH-02 看个人资料，证件号只给后 4 位）。按数据范围：名下的人只看名下客户，范围外和不存在一样 404。
   * 没交过 KYC 回 {@code {"kyc": null}}。
   */
  @GetMapping("/customers/{customerId}/archive")
  @RequiresPermission("KH-02")
  public Map<String, Object> archive(@PathVariable long customerId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    inScope(ctx, customerId);
    Map<String, Object> out = new java.util.HashMap<>();
    out.put("kyc", kyc.archive(customerId).map(a -> archiveView(ctx, a)).orElse(null));
    return out;
  }

  /** KYC 审核结果那几项（KH-05：看 KYC 资料·审核结果，31 §2）；没有 KH-05 的只看个人资料（KH-02），这几项整项不回 */
  static final List<String> REVIEW_FIELDS = List.of("status", "decidedAt", "decidedByName", "rejectCount", "verifiedAt", "verifiedByName");

  private static Map<String, Object> archiveView(AdminContext ctx, Kyc.Archive a) {
    Map<String, Object> m = new java.util.LinkedHashMap<>();
    m.put("applicationId", a.applicationId());
    m.put("version", a.version());
    m.put("status", a.status());
    m.put("docType", a.docType());
    m.put("last4", a.last4());
    m.put("submittedAt", a.submittedAt());
    m.put("decidedAt", a.decidedAt());
    m.put("decidedByName", a.decidedByName());
    m.put("rejectCount", a.rejectCount());
    m.put("fullName", a.fullName());
    m.put("address", a.address());
    m.put("phone", a.phone());
    m.put("purgedAt", a.purgedAt());
    m.put("verifiedAt", a.verifiedAt());
    m.put("verifiedByName", a.verifiedByName());
    if (!ctx.has("KH-05")) REVIEW_FIELDS.forEach(m::remove);
    return m;
  }

  /** 看完整证件号（AC-36-01，KH-03）：每次记一条高危审计"查看证件"；前端显示 30 秒后收起 */
  @PostMapping("/customers/{customerId}/doc-no")
  @RequiresPermission("KH-03")
  public Map<String, Object> docNo(@PathVariable long customerId, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    inScope(ctx, customerId);
    return Map.of("docNo", kyc.fullDocNo(customerId, ctx.staffId(), ctx.name(), ClientIp.of(req)));
  }

  /** 清理证件资料（AC-36-09，KH-18 ★，S-Q48）：原因必填，删证件文件和证件号，留"曾认证"记录，记高危审计 */
  @PostMapping("/customers/{customerId}/purge")
  @RequiresPermission("KH-18")
  public Map<String, Object> purge(@PathVariable long customerId, @RequestBody(required = false) Map<String, String> body, HttpServletRequest req) {
    AdminContext ctx = AdminContext.of(req);
    inScope(ctx, customerId);
    int n = kyc.purgeByAdmin(customerId, body == null ? null : body.get("reason"), ctx.staffId(), ctx.name(), ClientIp.of(req));
    return Map.of("files", n);
  }

  /**
   * 认证单的客户在不在看的人的数据范围里（crm-scope-fix#1）；认证单不存在、客户不在范围里都返回 false，调用处各自抛 404。
   * crm-async-dispatch#3#2：码不当参数传进来（以前传 code 再抛），调用处写字面量，后台英文键检查（arch/AdminErrorKeysTest）才看得见
   */
  private boolean applicationInScope(AdminContext ctx, long applicationId) {
    app.crm.common.web.DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new java.util.ArrayList<>(scope.args());
    args.add(applicationId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE " + scope.sql() + " AND a.id = ?",
        Integer.class, args.toArray());
    return n != null && n > 0;
  }

  /** 客户在不在这个员工的数据范围里（和客户档案同一口径：c.sales_id）；不在、不存在都 404 */
  private void inScope(AdminContext ctx, long customerId) {
    app.crm.common.web.DataScope.Clause scope = ctx.scope("c.sales_id");
    List<Object> args = new java.util.ArrayList<>(scope.args());
    args.add(customerId);
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer c WHERE " + scope.sql() + " AND c.id = ?", Integer.class, args.toArray());
    if (n == null || n == 0) throw new BizException(404, "CUSTOMER_NOT_FOUND", "客户不存在");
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
