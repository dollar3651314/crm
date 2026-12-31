package app.crm.kyc.internal;

import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.crypto.DocCrypto;
import app.crm.common.error.BizException;
import app.crm.common.guard.ExcludedCountries;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ServerTime;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.common.text.SafeText;
import app.crm.kyc.api.KycReject;
import app.crm.kyc.api.Kyc;
import app.crm.customer.api.MaskedName;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.Notices;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * KYC 提交、审核、撤销（说明书 02、37）。一次提交一个版本；旧版本不改（表上只写新行）。
 * <p><b>证件号</b>：AES-256-GCM 加密存，另存 HMAC 盲索引（查重复）和后 4 位（显示）；<b>证件图</b>：加密后存磁盘，库里只有随机文件键。
 * <p><b>驳回</b>：逐项写 {@code kyc_reject_item}（每项都要原因，AC-02-55），再经审批中心驳回一次；累计 3 次锁住补件入口（AC-02-07）。
 * <p><b>审计</b>：提交（客户）、通过 / 驳回（审批中心）、撤销、看证件（KH-03）、重置驳回次数。
 */
@Service
public class KycService implements Kyc {
  static final int MAX_BYTES = 10 * 1024 * 1024;
  static final Set<String> TYPES = Set.of("image/jpeg", "image/png", "application/pdf");
  static final int LOCK_AFTER = 3;
  /** 入口校验上限，和 V9 的列长一致（超长在入口 400，不要撞到库再 500，PR-③ 返工 🟡6） */
  static final int DOC_NO_MAX = 32;
  static final int ITEM_MAX = 32;
  static final int REASON_CODE_MAX = 32;
  static final int REASON_TEXT_MAX = 500;

  /** 撤销认证时锁这位客户已通过的单：钉死 (客户, 版本号) 唯一键（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String APPROVED_SQL = "SELECT a.id FROM kyc_application a FORCE INDEX (uk_kyc_application_version) WHERE a.customer_id = ? AND a.status = 'APPROVED'"
      + " FOR UPDATE OF a";

  private final JdbcTemplate jdbc;
  /** 员工站内信（B6-10：E-05 / E-06 给销售） */
  private final Notices staffNotices;
  private final DocCrypto crypto;
  private final Customers customers;
  private final ApprovalCenter approvals;
  private final TemplateMailer mailer;
  private final Audit audit;
  private final Clock clock;
  private final Path dir;
  private final ExcludedCountries excluded;

  public KycService(JdbcTemplate jdbc, DocCrypto crypto, Customers customers,
      @org.springframework.context.annotation.Lazy ApprovalCenter approvals, TemplateMailer mailer, Audit audit, Clock clock,
      @Value("${crm.kyc.dir:./data/kyc}") String dir, ExcludedCountries excludedCountries, Notices staffNotices) {
    this.jdbc = jdbc;
    this.staffNotices = staffNotices;
    this.crypto = crypto;
    this.customers = customers;
    this.approvals = approvals;
    this.mailer = mailer;
    this.audit = audit;
    this.clock = clock;
    this.dir = Path.of(dir);
    this.excluded = excludedCountries;
  }

  // ------------------------------------------------------------------ 提交

  @Override
  @Transactional
  public long submit(long customerId, Submit s, String ip) {
    // 先锁客户行（PR-③ 返工 🟡5）：两个标签页同时提交，第二个在这里排队，后面的版本号 / 唯一键就不会撞成 500、也不会留孤儿文件
    lockCustomer(customerId);
    Customers.Customer c = customers.get(customerId);
    if (c.kycLocked()) throw new BizException(403, "KYC_LOCKED", "补件入口已关闭，请联系客服");
    if (Customers.DISABLED.equals(c.status())) throw new BizException(403, "CUSTOMER_DISABLED", "账号已停用，请联系客服");
    if (pending(customerId)) throw new BizException(409, "KYC_PENDING", "已有一份待审的认证资料，请等审核结果");
    // crm-regression-fix-a#1 X22：已认证再提交，以前走到"个人资料必填"报"请选择居住国家"，和真实原因对不上
    if (approved(customerId)) throw new BizException(409, "KYC_ALREADY_VERIFIED", "你已经通过认证，不用再提交");
    Prev prev = previous(customerId);
    Set<String> open = openItems(prev);
    LocalDate today = ServerTime.serverDay(clock.instant());
    List<String> toSign = unsigned(customerId);
    if (!toSign.isEmpty()) checkAgreements(s);

    // ---- 个人资料：没有上一版（或上一版不是驳回）全填；补件时只有"个人资料"被驳回才能改，否则沿用上一版（G5）
    Profile pf;
    if (prev == null || open.contains(KycReject.PROFILE)) {
      pf = profile(s, today);
      if (prev != null && !pf.docType().equals(prev.docType()) && !open.containsAll(KycReject.imagesFor(prev.docType()))) {
        throw new BizException(400, "DOC_TYPE_LOCKED", "证件图没有被驳回，不能换证件类型");
      }
    } else {
      if (filled(s.docNo(), s.expiry(), s.birthDate(), s.residenceCountry(), s.nationality(), s.fullName(), s.address(), s.phone())
          || (filled(s.docType()) && !prev.docType().equals(s.docType().strip().toUpperCase(Locale.ROOT)))) {
        throw new BizException(400, "KYC_ITEM_NOT_REJECTED", "个人资料没有被驳回，不用重填", Map.<String, Object>of("item", KycReject.PROFILE));
      }
      // 名单可能在两次提交之间变了：沿用的居住国家照样再查一次
      if (excluded.contains(prev.residence())) throw new BizException(400, "COUNTRY_EXCLUDED", "暂不对你所在的国家和地区提供服务");
      pf = null;
    }
    String docType = pf != null ? pf.docType() : prev.docType();

    // ---- 文件：这种证件要的每一项，要么这次传（新提交、被驳回、上一版没有），要么沿用上一版那一份；传了没被驳回的项 400
    Map<String, Upload> files = checkFiles(s.files());
    Map<String, Long> reuse = new LinkedHashMap<>();
    List<String> needed = KycReject.filesFor(docType);
    for (String k : files.keySet()) {
      if (!needed.contains(k)) throw new BizException(400, "DOC_KIND_INVALID", "这种证件不用传这一项", Map.<String, Object>of("item", k));
    }
    for (String k : needed) {
      Long old = prev == null || open.contains(k) ? null : prev.docs().get(k);
      if (old == null) continue;
      // 先报"传了不该传的"，再报"缺了该传的"（只传了一张没被驳回的，提示它比提示缺另一张更对得上）
      if (files.containsKey(k)) throw new BizException(400, "KYC_ITEM_NOT_REJECTED", "这一项没有被驳回，不用重传", Map.<String, Object>of("item", k));
      reuse.put(k, old);
    }
    for (String k : needed) {
      if (!reuse.containsKey(k) && !files.containsKey(k)) throw new BizException(400, "DOC_MISSING", missingText(k), Map.<String, Object>of("item", k));
    }

    int version = jdbc.queryForObject("SELECT COALESCE(MAX(version_no), 0) + 1 FROM kyc_application WHERE customer_id = ?", Integer.class, customerId);
    // 驳回次数属于客户，不属于某一份资料：新版本接着累计（否则每次重交都从 0 开始，3 次锁定永远到不了）
    int carried = jdbc.queryForObject("SELECT COALESCE(MAX(reject_count), 0) FROM kyc_application WHERE customer_id = ?", Integer.class, customerId);
    LocalDateTime now = ClockConfig.utc(clock);
    if (pf != null) {
      jdbc.update("INSERT INTO kyc_application (customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, doc_expiry, nationality,"
          + " reject_count, submitted_at, full_name, address, phone, residence_country) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", customerId, version,
          "SUBMITTED", docType, crypto.encrypt(customerId, pf.docNo()), crypto.blindIndex(pf.docNo()), DocCrypto.last4(pf.docNo()),
          java.sql.Date.valueOf(pf.expiry()), pf.nationality(), carried, now, pf.fullName(), pf.address(), pf.phone(), pf.residence());
    } else {
      // 证件号复制密文 + 盲索引 + 后 4 位（同一个客户，AAD 相同，照样解得开，不解密再加密）；其余字段原样复制。
      // 先读出来再插（不用 INSERT … SELECT：那会给上一版加共享锁，多一张表的锁）
      Map<String, Object> p = jdbc.queryForMap("SELECT doc_no_enc, doc_no_hmac, doc_no_last4, doc_expiry, nationality, full_name, address, phone,"
          + " residence_country FROM kyc_application WHERE id = ?", prev.id());
      jdbc.update("INSERT INTO kyc_application (customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, doc_expiry, nationality,"
          + " reject_count, submitted_at, full_name, address, phone, residence_country) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", customerId, version, "SUBMITTED",
          docType, p.get("doc_no_enc"), p.get("doc_no_hmac"), p.get("doc_no_last4"), p.get("doc_expiry"), p.get("nationality"), carried, now, p.get("full_name"),
          p.get("address"), p.get("phone"), p.get("residence_country"));
    }
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    // 回滚清理先注册、再写文件（PR #23 联合审查 🟡2）：以前写完全部文件才注册，第 2 个文件写失败时第 1 个 .enc 没人删，留成孤儿。
    // 传的是可变 list，写成一个加一个；回滚时删 list 里已经有的。沿用的文件不在 list 里（它属于上一版，回滚不能删）
    List<Path> written = new ArrayList<>();
    cleanOnRollback(written);
    for (Upload f : files.values()) written.add(saveFile(id, customerId, f, now));
    for (Map.Entry<String, Long> e : reuse.entrySet()) {
      jdbc.update("INSERT INTO kyc_doc_use (application_id, kind, doc_id) VALUES (?,?,?)", id, e.getKey(), e.getValue());
    }
    for (String a : toSign) {
      jdbc.update("INSERT INTO customer_agreement (customer_id, agreement, version, accepted_at, ip) VALUES (?,?,?,?,?)", customerId, a, AGREEMENTS.get(a), now,
          ip);
    }

    long approvalId = approvals.create("KYC", String.valueOf(id), "KYC 认证 v" + version + "（" + c.no() + "）",
        "{\"applicationId\":" + id + ",\"version\":" + version + "}", "CUSTOMER", customerId, maskEmail(c.email()), Actor.system(), ip);
    String approvalNo = jdbc.queryForObject("SELECT approval_no FROM approval WHERE id = ?", String.class, approvalId);
    jdbc.update("UPDATE kyc_application SET approval_no = ? WHERE id = ?", approvalNo, id);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("version", version);
    after.put("docType", docType);
    after.put("docNo", pf != null ? Audit.CHANGED : "沿用上一版");
    if (!reuse.isEmpty()) after.put("reused", List.copyOf(reuse.keySet()));
    if (!toSign.isEmpty()) after.put("agreements", toSign.stream().map(a -> a + " " + AGREEMENTS.get(a)).toList());
    audit.write(new Entry(new Actor(Audit.ActorType.CUSTOMER, customerId, c.no()), "客户资料", "kyc_application", String.valueOf(id), "提交认证", null, after, null,
        ip, null, false));
    return id;
  }

  /** 上一版（只在它被驳回时有用：补件沿用它）：资料、各项文件（没清理的） */
  record Prev(long id, String docType, String residence, boolean hasProfile, Map<String, Long> docs, List<RejectItem> rejected) {}

  /** 一次提交里填的个人资料（已校验、已规范化） */
  record Profile(String docType, String docNo, LocalDate expiry, String nationality, String residence, String fullName, String address, String phone) {}

  static final int NAME_MAX = 100;
  static final int ADDRESS_MAX = 255;
  static final int PHONE_MAX = 32;

  /** 最新一版是"已驳回"就返回它；没有、待审、已通过、已撤销都返回 null（全部重填） */
  private Prev previous(long customerId) {
    List<Prev> l = jdbc.query("SELECT id, status, doc_type, residence_country, full_name FROM kyc_application WHERE customer_id = ? ORDER BY version_no DESC LIMIT 1",
        (rs, i) -> "REJECTED".equals(rs.getString(2)) ? new Prev(rs.getLong(1), rs.getString(3), rs.getString(4), rs.getString(5) != null, docsOf(rs.getLong(1)),
            items(rs.getLong(1))) : null, customerId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 这一版用到的文件（项 → kyc_doc.id），已清理的不算 */
  private Map<String, Long> docsOf(long applicationId) {
    Map<String, Long> m = new LinkedHashMap<>();
    jdbc.query("SELECT u.kind, u.doc_id FROM kyc_doc_use u JOIN kyc_doc d ON d.id = u.doc_id WHERE u.application_id = ? AND d.purged_at IS NULL ORDER BY u.kind",
        (org.springframework.jdbc.core.RowCallbackHandler) rs -> m.put(rs.getString(1), rs.getLong(2)), applicationId);
    return m;
  }

  /**
   * 下一次提交要填的项（驳回项码）：没有上一版是全部；上一版被驳回时 = 被驳回的项 + 上一版缺的文件（B2 之前没有自拍）+ 上一版没存个人资料时的"个人资料"。
   * 驳回项里有清单外的码（B2 之前的旧数据）就当全部重填。
   */
  static Set<String> openItems(Prev prev) {
    if (prev == null) return Set.copyOf(KycReject.ITEMS.stream().map(KycReject.Label::code).toList());
    Set<String> open = new java.util.HashSet<>();
    for (RejectItem r : prev.rejected()) {
      if (!KycReject.isItem(r.item())) return openItems(null);
      open.add(r.item());
    }
    for (String k : KycReject.filesFor(prev.docType())) if (!prev.docs().containsKey(k)) open.add(k);
    if (!prev.hasProfile() || prev.residence() == null) open.add(KycReject.PROFILE);
    return open;
  }

  private Profile profile(Submit s, LocalDate today) {
    String residence = country(s.residenceCountry(), "居住国家");
    if (excluded.contains(residence)) throw new BizException(400, "COUNTRY_EXCLUDED", "暂不对你所在的国家和地区提供服务");
    checkAdult(s.birthDate(), today);
    String docType = s.docType() == null ? "" : s.docType().strip().toUpperCase(Locale.ROOT);
    if (!Set.of("ID_CARD", "PASSPORT").contains(docType)) throw new BizException(400, "DOC_TYPE_INVALID", "证件类型只能选身份证或护照");
    String docNo = DocCrypto.normalize(s.docNo());
    if (docNo.isEmpty() || docNo.length() < 5) throw new BizException(400, "DOC_NO_INVALID", "请填证件号");
    if (docNo.codePointCount(0, docNo.length()) > DOC_NO_MAX) throw new BizException(400, "DOC_NO_INVALID", "证件号太长");
    LocalDate expiry = expiryOf(s.expiry(), today);
    String nationality = country(s.nationality(), "国籍");
    String name = text(s.fullName(), NAME_MAX, "NAME_INVALID", "姓名");
    String address = text(s.address(), ADDRESS_MAX, "ADDRESS_INVALID", "居住地址");
    String phone = phone(s.phone());
    return new Profile(docType, docNo, expiry, nationality, residence, name, address, phone);
  }

  /** 必填的一行文字：去首尾空白、不许控制 / 方向控制 / 看不见的字、按字数限长（和列长一致，超长在入口 400） */
  static String text(String v, int max, String code, String what) {
    String t = v == null ? "" : v.strip();
    if (t.isEmpty()) throw new BizException(400, code, "请填" + what);
    if (t.codePointCount(0, t.length()) > max) throw new BizException(400, code, what + "最多 " + max + " 个字", Map.<String, Object>of("max", max));
    String bad = SafeText.firstBad(t);
    if (bad != null) throw new BizException(400, code, what + "里有不允许的字（" + bad + "）", Map.<String, Object>of("char", bad));
    return t;
  }

  /** 手机：可带 +，数字 6～20 个，中间可以有空格和连字符；存去掉空格、连字符的写法 */
  static String phone(String v) {
    String t = v == null ? "" : v.strip();
    if (t.isEmpty()) throw new BizException(400, "PHONE_INVALID", "请填手机");
    if (t.length() > PHONE_MAX || !t.matches("\\+?[0-9][0-9 \\-]*[0-9]")) throw new BizException(400, "PHONE_INVALID", "手机号格式不对");
    String digits = t.replaceAll("[ \\-]", "");
    int n = digits.startsWith("+") ? digits.length() - 1 : digits.length();
    if (n < 6 || n > 20) throw new BizException(400, "PHONE_INVALID", "手机号格式不对");
    return digits;
  }

  private static boolean filled(String... vs) {
    for (String v : vs) if (v != null && !v.isBlank()) return true;
    return false;
  }

  private static String missingText(String kind) {
    return switch (kind) {
      case "ID_FRONT", "ID_BACK" -> "身份证要传正、反两面";
      case "PASSPORT" -> "护照要传资料页";
      case "SELFIE" -> "请传自拍";
      default -> "请传地址证明";
    };
  }

  /** 还没签当前版本的协议（D1） */
  private List<String> unsigned(long customerId) {
    List<String> out = new ArrayList<>();
    for (String a : List.of("TERMS", "RISK")) {
      Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM customer_agreement WHERE customer_id = ? AND agreement = ? AND version = ?", Integer.class,
          customerId, a, AGREEMENTS.get(a));
      if (n == null || n == 0) out.add(a);
    }
    return out;
  }

  /** 没签过当前版本：两份都要勾，而且勾的就是当前版本（页面开着时协议改版了，按旧版本勾的不算） */
  private static void checkAgreements(Submit s) {
    if (s.terms() == null || s.terms().isBlank() || s.risk() == null || s.risk().isBlank()) {
      throw new BizException(400, "AGREEMENT_REQUIRED", "请先阅读并勾选条款和风险揭示");
    }
    if (!AGREEMENTS.get("TERMS").equals(s.terms().strip()) || !AGREEMENTS.get("RISK").equals(s.risk().strip())) {
      throw new BizException(400, "AGREEMENT_OUTDATED", "协议已更新，请刷新页面重新阅读并勾选", Map.<String, Object>of("versions", AGREEMENTS));
    }
  }

  @Override
  public Optional<View> latest(long customerId) {
    boolean locked = customers.get(customerId).kycLocked();
    boolean sign = !unsigned(customerId).isEmpty();
    List<View> l = jdbc.query("SELECT id, version_no, status, doc_type, doc_no_last4, submitted_at, decided_at FROM kyc_application WHERE customer_id = ?"
        + " ORDER BY version_no DESC LIMIT 1", (rs, i) -> {
          String status = rs.getString(3);
          List<String> open = List.of();
          if ("REJECTED".equals(status) && !locked) open = order(openItems(previous(customerId)), rs.getString(4));
          else if ("REVOKED".equals(status)) open = order(openItems(null), rs.getString(4));
          return new View(rs.getInt(2), status, items(rs.getLong(1)), locked, rs.getString(4), rs.getString(5), open, sign,
              rs.getObject(6, LocalDateTime.class), rs.getObject(7, LocalDateTime.class));
        }, customerId);
    return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
  }

  /** 按驳回项清单的顺序，只列这种证件有的项（换证件类型时要传的新证件图由前端按 requiredSlots 显示） */
  private static List<String> order(Set<String> items, String docType) {
    return KycReject.itemsFor(docType).stream().filter(items::contains).toList();
  }

  @Override
  public Review review(long applicationId) {
    List<Review> l = jdbc.query("SELECT a.id, a.customer_id, c.customer_no, c.name, a.version_no, a.status, a.doc_type, a.doc_no_last4, a.doc_expiry,"
        + " COALESCE(a.residence_country, c.country_code), a.nationality, a.doc_no_hmac, a.approval_no, ap.claimed_by_name, c.email, a.full_name, a.address,"
        + " a.phone, a.reject_count FROM kyc_application a"
        + " JOIN customer c ON c.id = a.customer_id LEFT JOIN approval ap ON ap.approval_no = a.approval_no WHERE a.id = ?",
        (rs, i) -> new Review(rs.getLong(1), rs.getLong(2), rs.getString(3),
            rs.getString(4) == null ? maskEmail(rs.getString(15)) : rs.getString(4), rs.getInt(5), rs.getString(6), rs.getString(7), rs.getString(8),
            rs.getObject(9, LocalDate.class), rs.getString(10), rs.getString(11), items(rs.getLong(1)), false, null, null, rs.getString(13),
            rs.getString(14), rs.getString(16), rs.getString(17), rs.getString(18), List.of(), rs.getInt(19)), applicationId);
    if (l.isEmpty()) throw new BizException(404, "KYC_NOT_FOUND", "没有这张认证单");
    Review r = l.get(0);
    String hmac = jdbc.queryForObject("SELECT doc_no_hmac FROM kyc_application WHERE id = ?", String.class, applicationId);
    List<String> dup = jdbc.query("SELECT customer_no FROM customer WHERE id = (SELECT customer_id FROM kyc_application WHERE doc_no_hmac = ? AND"
        + " customer_id <> ? AND status = 'APPROVED' ORDER BY id DESC LIMIT 1)", (rs, i) -> rs.getString(1), hmac, r.customerId());
    String nationalityExcluded = r.nationality() != null && excluded.contains(r.nationality()) ? r.nationality() : null;
    // G8：这一版的文件（含沿用上一版的那几份），按驳回项清单的顺序
    List<String> order = KycReject.ITEMS.stream().map(KycReject.Label::code).toList();
    List<Doc> docs = new ArrayList<>(jdbc.query("SELECT d.id, u.kind, d.content_type, d.bytes FROM kyc_doc_use u JOIN kyc_doc d ON d.id = u.doc_id"
        + " WHERE u.application_id = ? AND d.purged_at IS NULL", (rs, i) -> new Doc(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4)),
        applicationId));
    docs.sort((x, y) -> Integer.compare(order.indexOf(x.kind()), order.indexOf(y.kind())));
    return new Review(r.applicationId(), r.customerId(), r.customerNo(), r.customerName(), r.version(), r.status(), r.docType(), r.last4(), r.expiry(),
        r.residenceCountry(), r.nationality(), r.rejectItems(), !dup.isEmpty(), dup.isEmpty() ? null : dup.get(0), nationalityExcluded, r.approvalNo(),
        r.claimedByName(), r.fullName(), r.address(), r.phone(), List.copyOf(docs), r.rejectCount());
  }

  private List<RejectItem> items(long applicationId) {
    return jdbc.query("SELECT item, reason_code, reason_text FROM kyc_reject_item WHERE application_id = ? ORDER BY id", (rs, i) -> new RejectItem(
        rs.getString(1), rs.getString(2), rs.getString(3)), applicationId);
  }

  @Override
  @Transactional
  public void revoke(long customerId, String reason, long staffId, String staffName, String ip) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填撤销原因");
    if (reason.codePointCount(0, reason.length()) > REASON_TEXT_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    lockCustomer(customerId);
    // 只撤销"已通过"的单；没有就 409，而且一行都不写、审计也不写（PR-③ 返工 🔴7）
    List<Long> approved = jdbc.query(APPROVED_SQL, (rs, i) -> rs.getLong(1), customerId);
    if (approved.isEmpty()) throw new BizException(409, "NO_APPROVED_KYC", "这个客户没有已通过的认证，不能撤销");
    LocalDateTime now = ClockConfig.utc(clock);
    String before = customers.get(customerId).status();
    jdbc.update("UPDATE kyc_application SET status = 'REVOKED', decided_at = ?, decided_by = ? WHERE id = ?", now, staffId, approved.get(0));
    // 被禁用的客户保持禁用（以前一律改成 REGISTERED，等于把禁用放出来了）
    String after = Customers.DISABLED.equals(before) ? Customers.DISABLED : Customers.REGISTERED;
    jdbc.update("UPDATE customer SET status = ?, kyc_verified_at = NULL, updated_by_type = 'STAFF', updated_by = ?, updated_at = ? WHERE id = ?", after,
        staffId, now, customerId);
    app.crm.customer.api.CustomerLocks.noteStatus(customerId, after); // 规则 15 #11：同步本事务存的客户状态（addNotice 用）
    notice(customerId, "E-07", "认证已撤销", "Verification revoked", "你的身份认证已被撤销，原因：" + reason.strip() + "。请重新提交认证资料。",
        "Your identity verification has been revoked. Reason: " + reason.strip() + ". Please submit your documents again.", now);
    audit.write(new Entry(new Actor(Audit.ActorType.STAFF, staffId, staffName), "客户资料", "kyc_application", String.valueOf(customerId), "撤销认证",
        Map.of("status", "APPROVED"), Map.of("status", "REVOKED", "customerStatus", after), Map.of("reason", reason.strip()), ip, reason.strip(), true));
  }

  @Override
  @Transactional
  public void resetRejectCount(long customerId, long staffId, String staffName, String ip) {
    lockCustomer(customerId);
    LocalDateTime now = ClockConfig.utc(clock);
    boolean lockedBefore = customers.get(customerId).kycLocked();
    jdbc.update("UPDATE customer SET kyc_locked = 0, updated_by_type = 'STAFF', updated_by = ?, updated_at = ? WHERE id = ?", staffId, now, customerId);
    jdbc.query("SELECT a.id FROM kyc_application a WHERE a.customer_id = ? ORDER BY a.id FOR UPDATE OF a", (rs, i) -> rs.getLong(1), customerId);
    jdbc.update("UPDATE kyc_application SET reject_count = 0 WHERE customer_id = ?", customerId);
    audit.write(new Entry(new Actor(Audit.ActorType.STAFF, staffId, staffName), "客户资料", "customer", String.valueOf(customerId), "重置 KYC 驳回次数",
        Map.of("kycLocked", lockedBefore), Map.of("kycLocked", false), null, ip, null, false));
  }

  @Override
  public Optional<Archive> archive(long customerId) {
    List<Archive> l = jdbc.query("SELECT a.id, a.version_no, a.status, a.doc_type, a.doc_no_last4, a.submitted_at, a.decided_at, s.name, a.reject_count,"
        + " a.full_name, a.address, a.phone FROM kyc_application a LEFT JOIN staff s ON s.id = a.decided_by WHERE a.customer_id = ? ORDER BY a.version_no DESC LIMIT 1",
        (rs, i) -> new Archive(rs.getLong(1), rs.getInt(2), rs.getString(3), rs.getString(4), emptyToNull(rs.getString(5)), rs.getObject(6, LocalDateTime.class),
            rs.getObject(7, LocalDateTime.class), rs.getString(8), rs.getInt(9), rs.getString(10), rs.getString(11), rs.getString(12), null, null, null),
        customerId);
    if (l.isEmpty()) return Optional.empty();
    Archive a = l.get(0);
    LocalDateTime purged = jdbc.query("SELECT MAX(d.purged_at) FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ?",
        rs -> rs.next() ? rs.getObject(1, LocalDateTime.class) : null, customerId);
    // "曾认证"记录：最近一次通过的那一版（撤销后也留着，清理证件资料不动它）
    List<Object[]> ok = jdbc.query("SELECT a.decided_at, s.name FROM kyc_application a LEFT JOIN staff s ON s.id = a.decided_by"
        + " WHERE a.customer_id = ? AND a.status IN ('APPROVED','REVOKED') ORDER BY a.version_no DESC LIMIT 1",
        (rs, i) -> new Object[] {rs.getObject(1, LocalDateTime.class), rs.getString(2)}, customerId);
    return Optional.of(new Archive(a.applicationId(), a.version(), a.status(), a.docType(), purged != null ? null : a.last4(), a.submittedAt(), a.decidedAt(),
        a.decidedByName(), a.rejectCount(), a.fullName(), a.address(), a.phone(), purged, ok.isEmpty() ? null : (LocalDateTime) ok.get(0)[0],
        ok.isEmpty() ? null : (String) ok.get(0)[1]));
  }

  private static String emptyToNull(String v) {
    return v == null || v.isEmpty() ? null : v;
  }

  @Override
  public String fullDocNo(long customerId, long staffId, String staffName, String ip) {
    List<Object[]> l = jdbc.query("SELECT id, doc_no_enc FROM kyc_application WHERE customer_id = ? ORDER BY version_no DESC LIMIT 1",
        (rs, i) -> new Object[] {rs.getLong(1), rs.getBytes(2)}, customerId);
    if (l.isEmpty()) throw new BizException(404, "KYC_NOT_FOUND", "这个客户还没交认证资料");
    byte[] enc = (byte[]) l.get(0)[1];
    if (enc == null || enc.length == 0) throw new BizException(410, "DOC_PURGED", "证件资料已清理，看不到证件号");
    String plain = crypto.decrypt(customerId, enc);
    audit.write(new Entry(new Actor(Audit.ActorType.STAFF, staffId, staffName), "证件查看", "kyc_application", String.valueOf(l.get(0)[0]), "查看证件", null, null,
        Map.of("what", "完整证件号", "customerId", customerId), ip, null, true));
    return plain;
  }

  @Override
  @Transactional
  public int purgeByAdmin(long customerId, String reason, long staffId, String staffName, String ip) {
    if (reason == null || reason.isBlank()) throw new BizException(400, "REASON_REQUIRED", "请填清理原因");
    if (reason.codePointCount(0, reason.length()) > REASON_TEXT_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 500 个字");
    lockCustomer(customerId);
    // 客户行已锁（提交、补件、审核都先锁客户行），认证单不再另锁（锁顺序：客户行在认证单前，purgeCustomerDocs 里还会再锁一次客户行）
    List<Long> apps = jdbc.query("SELECT a.id FROM kyc_application a WHERE a.customer_id = ? ORDER BY a.id", (rs, i) -> rs.getLong(1), customerId);
    if (apps.isEmpty()) throw new BizException(409, "NO_KYC", "这个客户没有认证资料，不用清理");
    Integer left = jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ? AND LENGTH(doc_no_enc) > 0", Integer.class, customerId);
    Integer files = jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id WHERE a.customer_id = ?"
        + " AND d.purged_at IS NULL", Integer.class, customerId);
    if ((left == null || left == 0) && (files == null || files == 0)) throw new BizException(409, "ALREADY_PURGED", "证件资料已经清理过了");
    // 客户行上面已锁：直接清，不再锁一次（规则 15 #26：以前进 purgeCustomerDocs 又锁一次客户行，排在上面的普通读之后，分析器按"读后锁"报；
    // 锁的是本事务已持有的同一行，没有真正的等待，改成不重锁）
    int n = purgeDocsLocked(customerId);
    // 证件号也清掉（AC-36-09"证件号都没了"）：密文、后 4 位置空串（两列 NOT NULL，不改表）；盲索引留着查重复证件用，看不出号码
    jdbc.update("UPDATE kyc_application SET doc_no_enc = ?, doc_no_last4 = '' WHERE customer_id = ?", new byte[0], customerId);
    audit.write(new Entry(new Actor(Audit.ActorType.STAFF, staffId, staffName), "客户资料", "customer", String.valueOf(customerId), "清理证件资料",
        Map.of("files", files == null ? 0 : files), Map.of("files", 0), Map.of("applications", apps.size()), ip, reason.strip(), true));
    return n;
  }

  @Override
  public byte[] openDoc(long applicationId, long docId, long staffId, String staffName, String ip) {
    // 这一版用到的文件（含沿用上一版的，D11），已清理的当没有
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.file_key, a.customer_id FROM kyc_doc_use u JOIN kyc_doc d ON d.id = u.doc_id"
        + " JOIN kyc_application a ON a.id = u.application_id WHERE u.application_id = ? AND u.doc_id = ? AND d.purged_at IS NULL", applicationId, docId);
    if (rows.isEmpty()) throw new BizException(404, "DOC_NOT_FOUND", "没有这个文件");
    long customerId = ((Number) rows.get(0).get("customer_id")).longValue();
    String key = String.valueOf(rows.get(0).get("file_key"));
    try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      crypto.decryptFile(customerId, dir.resolve(key), out);
      audit.write(new Entry(new Actor(Audit.ActorType.STAFF, staffId, staffName), "证件查看", "kyc_doc", String.valueOf(docId), "查看证件", null, null,
          Map.of("applicationId", applicationId), ip, null, true));
      return out.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException("读证件文件失败", e);
    }
  }

  @Override
  @Transactional
  public int purgeCustomerDocs(long customerId) {
    lockCustomer(customerId);
    return purgeDocsLocked(customerId);
  }

  /** 清这个客户的证件文件（调用方已锁客户行） */
  private int purgeDocsLocked(long customerId) {
    LocalDateTime now = ClockConfig.utc(clock);
    // 只按客户整体（D11 ①）：这个客户所有版本上传过的文件，每个文件（kyc_doc 一行）删一次，不管被几版共用
    // 客户行已锁：提交、补件、审核都先锁客户行，这里不再另锁文件行
    List<Map<String, Object>> docs = jdbc.queryForList("SELECT d.id, d.file_key FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id"
        + " WHERE a.customer_id = ? AND d.purged_at IS NULL ORDER BY d.id", customerId);
    List<String> keys = new ArrayList<>();
    for (Map<String, Object> d : docs) {
      jdbc.update("UPDATE kyc_doc SET purged_at = ? WHERE id = ?", now, ((Number) d.get("id")).longValue());
      keys.add(String.valueOf(d.get("file_key")));
    }
    jdbc.update("UPDATE kyc_application SET full_name = NULL, address = NULL, phone = NULL WHERE customer_id = ?", customerId);
    List<Path> paths = keys.stream().map(dir::resolve).toList();
    // 提交以后才删磁盘上的文件：事务回滚时文件还在、库里也没记清理（不会出现"库里说还在、文件没了"）
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
        @Override
        public void afterCommit() {
          deleteAll(paths);
        }
      });
    } else {
      deleteAll(paths);
    }
    return keys.size();
  }

  private static void deleteAll(List<Path> paths) {
    for (Path p : paths) {
      try {
        Files.deleteIfExists(p);
      } catch (IOException e) {
        // 删不掉的留在磁盘上：库里已记清理，孤儿核对（crm kyc-orphans）会把它列进"库里没有"，运维照常删；日志不写文件键
        org.slf4j.LoggerFactory.getLogger(KycService.class).warn("清理证件资料：有文件没删掉，请跑 crm kyc-orphans");
      }
    }
  }

  // ------------------------------------------------------------------ 内部

  /** 有没有一份"已通过"的认证（被撤销的是 REVOKED，不算；撤销后可以重新提交） */
  private boolean approved(long customerId) {
    List<Long> l = jdbc.query("SELECT id FROM kyc_application WHERE customer_id = ? AND status = 'APPROVED' LIMIT 1", (rs, i) -> rs.getLong(1), customerId);
    return !l.isEmpty();
  }

  private boolean pending(long customerId) {
    List<Long> l = jdbc.query("SELECT id FROM kyc_application WHERE customer_id = ? AND status = 'SUBMITTED'", (rs, i) -> rs.getLong(1), customerId);
    return !l.isEmpty();
  }

  private Path saveFile(long applicationId, long customerId, Upload f, LocalDateTime now) {
    String key;
    try (java.io.InputStream in = f.open()) {
      key = crypto.encryptFile(customerId, dir, in);
    } catch (IOException e) {
      throw new IllegalStateException("存证件文件失败", e);
    }
    try {
      jdbc.update("INSERT INTO kyc_doc (application_id, kind, file_key, content_type, bytes, uploaded_at) VALUES (?,?,?,?,?,?)", applicationId, f.kind(),
          key, f.contentType(), f.size(), now);
      long docId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      jdbc.update("INSERT INTO kyc_doc_use (application_id, kind, doc_id) VALUES (?,?,?)", applicationId, f.kind(), docId);
      return dir.resolve(key);
    } catch (RuntimeException e) {
      // 库写失败：这一份已经落盘的文件马上删掉（别留孤儿）。以前文件键在 try 块里、catch 拿不到，删的是不存在的 "none"，
      // 文件照样留下（第 2 轮 🟡10 核对时发现）
      try {
        Files.deleteIfExists(dir.resolve(key));
      } catch (IOException ignore) {
        // 清理失败不影响主错误，日志里也不写文件键
      }
      throw e;
    }
  }

  /** 最近这么久内写的文件可能是正在提交的单（事务还没提交），孤儿核对单独列出来、提醒先别动 */
  static final java.time.Duration ORPHAN_GRACE = java.time.Duration.ofMinutes(10);

  /**
   * 孤儿证件文件核对（第 2 轮 🟡10，{@code crm kyc-orphans}）：<b>只列出，不删除</b>。进程在"文件已落盘、事务没提交"之间被杀，
   * 回滚清理（{@link #cleanOnRollback}）不会跑，就会留下没有库记录的 {@code .enc}；加密写到一半被杀留下 {@code .enc.tmp}。
   * 反过来，库里有记录、磁盘上没有文件的也列出来（卷丢了、被手工删了）。只返回文件名（随机键），不碰内容、不解密。
   */
  @Override
  public OrphanReport orphans() {
    // 清理过的文件磁盘上本来就没有，不算"库里有、磁盘没有"；清理后没删掉的文件会列进"库里没有"（运维照常删）
    Set<String> known = new java.util.HashSet<>(jdbc.queryForList("SELECT file_key FROM kyc_doc WHERE purged_at IS NULL", String.class));
    List<String> noRow = new ArrayList<>();
    List<String> temp = new ArrayList<>();
    List<String> recent = new ArrayList<>();
    Set<String> onDisk = new java.util.HashSet<>();
    java.time.Instant cutoff = clock.instant().minus(ORPHAN_GRACE);
    if (Files.isDirectory(dir)) {
      try (var s = Files.list(dir)) {
        for (Path p : s.sorted().toList()) {
          String name = p.getFileName().toString();
          if (!Files.isRegularFile(p)) continue;
          onDisk.add(name);
          if (known.contains(name)) continue;
          boolean fresh = Files.getLastModifiedTime(p).toInstant().isAfter(cutoff);
          if (fresh) recent.add(name);
          else if (name.endsWith(".tmp")) temp.add(name);
          else noRow.add(name);
        }
      } catch (IOException e) {
        throw new java.io.UncheckedIOException("读不了证件目录", e);
      }
    }
    List<String> missing = known.stream().filter(k -> !onDisk.contains(k)).sorted().toList();
    return new OrphanReport(dir.toAbsolutePath().toString(), onDisk.size(), known.size(), noRow, temp, recent, missing);
  }

  /**
   * 事务回滚时删掉这一单已经落盘的文件（PR-③ 返工 🟡3）：后面任何一步失败（审批中心、审计、唯一键）都不能留下没人认领的证件图。
   * 提交成功就不动。written 是可变的，要在写文件<b>之前</b>注册、后面写一个加一个（PR #23 联合审查 🟡2）。
   */
  private static void cleanOnRollback(List<Path> written) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCompletion(int status) {
        if (status == STATUS_COMMITTED) return;
        for (Path p : written) {
          try {
            Files.deleteIfExists(p);
          } catch (IOException ignore) {
            // 尽力而为；运维按目录里没有库记录的 .enc 清理（项目地图"环境"一节）
          }
        }
      }
    });
  }

  /**
   * 审核（通过 / 驳回）前按全局顺序锁：<b>客户行 → 这张认证单</b>（第 2 轮 🟡2），和提交、撤销、重置驳回次数同向。
   * 客户号先不加锁读出来（认证单的 customer_id 建好就不变），锁上客户后再锁认证单。
   */
  ReviewLock lockForReview(long applicationId, Long customerId) {
    // 客户号由调用方事务外看好（认证单的 customer_id 建好就不变；规则 15 #30：以前在事务里先普通读认证单定了快照，锁上后读客户状态是旧的）
    if (customerId == null) throw new BizException(404, "KYC_NOT_FOUND", "没有这张认证单");
    lockCustomer(customerId);
    List<Object[]> st = jdbc.query("SELECT a.status, a.customer_id FROM kyc_application a WHERE a.id = ? FOR UPDATE OF a",
        (rs, i) -> new Object[] {rs.getString(1), rs.getLong(2)}, applicationId);
    if (st.isEmpty() || (long) st.get(0)[1] != customerId) throw new BizException(404, "KYC_NOT_FOUND", "没有这张认证单");
    return new ReviewLock(applicationId, customerId, (String) st.get(0)[0]);
  }

  /**
   * 审核前锁住的业务单（{@link #lockForReview} 的结果）：认证单号、客户号、加锁读到的认证单状态。审批中心把它原样交回处理器，
   * 通过 / 驳回直接用这一份，不在锁审批单之后再去锁认证单（锁顺序机器检查初跑查出"审批单 → 认证单"重锁，Amos 2026-12-12 定改成传结果）。
   * 只有本包能造（拿到它 = 本事务已按 客户行 → 认证单 锁住这两行）。
   */
  record ReviewLock(long applicationId, long customerId, String status) {}

  private void lockCustomer(long customerId) {
    List<String> l = jdbc.query("SELECT c.status FROM customer c WHERE c.id = ? FOR UPDATE OF c", (rs, i) -> rs.getString(1), customerId);
    if (l.isEmpty()) throw new BizException(404, "CUSTOMER_NOT_FOUND", "没有这个客户");
    app.crm.customer.api.CustomerLocks.registerHeld(customerId, l.get(0));
  }

  /** 18 岁：生日 + 18 年 ≤ 服务器日（AC-37-01：2008-12-10 不行、2008-12-09 行） */
  private static void checkAdult(String birthDate, LocalDate today) {
    if (birthDate == null || birthDate.isBlank()) throw new BizException(400, "BIRTHDAY_REQUIRED", "请填出生日期");
    LocalDate b;
    try {
      b = LocalDate.parse(birthDate.strip());
    } catch (java.time.format.DateTimeParseException e) {
      throw new BizException(400, "BIRTHDAY_INVALID", "出生日期格式不对");
    }
    if (b.isAfter(today)) throw new BizException(400, "BIRTHDAY_INVALID", "出生日期不对");
    if (b.plusYears(18).isAfter(today)) throw new BizException(400, "UNDER_18", "未满 18 岁不能认证");
  }

  /** 有效期必填（身份证和护照都要，K-4，B2；以前护照可以不填）、不能过期 */
  private static LocalDate expiryOf(String expiry, LocalDate today) {
    if (expiry == null || expiry.isBlank()) throw new BizException(400, "EXPIRY_REQUIRED", "请填证件有效期");
    LocalDate d;
    try {
      d = LocalDate.parse(expiry.strip());
    } catch (java.time.format.DateTimeParseException e) {
      throw new BizException(400, "EXPIRY_INVALID", "证件有效期格式不对");
    }
    if (d.isBefore(today)) throw new BizException(400, "DOC_EXPIRED", "证件已过期");
    return d;
  }

  /** 文件类型、大小（AC-02-04、AC-37-03、AC-37-07）；该传哪几项由 submit 按证件类型和驳回项判 */
  private static Map<String, Upload> checkFiles(Map<String, Upload> files) {
    Map<String, Upload> out = new LinkedHashMap<>();
    if (files != null) {
      for (Upload f : files.values()) {
        if (f == null) continue;
        String kind = f.kind() == null ? "" : f.kind().toUpperCase(Locale.ROOT);
        if (!KycReject.isItem(kind) || KycReject.PROFILE.equals(kind)) throw new BizException(400, "DOC_KIND_INVALID", "不认识的上传项");
        if (f.size() <= 0) throw new BizException(400, "DOC_EMPTY", "文件是空的");
        if (f.size() > MAX_BYTES) throw new BizException(400, "DOC_TOO_LARGE", "文件不能超过 10 MB");
        String declared = f.contentType() == null ? "" : f.contentType().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(declared)) throw new BizException(400, "DOC_TYPE_UNSUPPORTED", "只支持 JPG、PNG、PDF");
        // 按文件头（魔数）判类型，不信客户端给的 Content-Type（PR-③ 返工 🟡3）。
        // 只读开头 8 个字节：大于 1 MB 的上传在临时文件里，bytes() 是 null（第 3 轮 🔴F：以前 sniff(f.bytes()) 把所有大于 1 MB 的证件都拒了）；
        // withType 保留临时文件（以前用 bytes() 重建 Upload，临时文件丢了）
        String type = sniff(head(f));
        if (type == null) throw new BizException(400, "DOC_TYPE_UNSUPPORTED", "文件内容不是 JPG、PNG 或 PDF");
        out.put(kind, f.withType(type));
      }
    }
    return out;
  }

  /** 判型要读的字节数（PNG 签名 8 字节最长） */
  static final int SNIFF_BYTES = 8;

  private static byte[] head(Upload f) {
    try {
      return f.head(SNIFF_BYTES);
    } catch (IOException e) {
      throw new BizException(400, "UPLOAD_FAILED", "文件读不出来，请重试");
    }
  }

  /**
   * 文件头（🟢4 加强：以前 JPEG 只看前 3 个字节）：
   * <ul>
   *   <li>JPEG：FF D8 FF + 一个合法的段标记（E0～EF 的 APPn、DB 量化表、C0 / C2 帧头、C4 哈夫曼表、FE 注释）；</li>
   *   <li>PNG：完整 8 字节签名 89 50 4E 47 0D 0A 1A 0A；</li>
   *   <li>PDF："%PDF-" + 版本号"1." 或 "2."。</li>
   * </ul>
   * 认不出返回 null。
   */
  static String sniff(byte[] b) {
    if (b == null) return null;
    if (b.length >= 4 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8 && (b[2] & 0xff) == 0xFF && jpegMarker(b[3] & 0xff)) return "image/jpeg";
    if (b.length >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G' && (b[4] & 0xff) == 0x0D && (b[5] & 0xff) == 0x0A
        && (b[6] & 0xff) == 0x1A && (b[7] & 0xff) == 0x0A) return "image/png";
    if (b.length >= 7 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-' && (b[5] == '1' || b[5] == '2') && b[6] == '.') {
      return "application/pdf";
    }
    return null;
  }

  private static boolean jpegMarker(int m) {
    return (m >= 0xE0 && m <= 0xEF) || m == 0xDB || m == 0xC0 || m == 0xC2 || m == 0xC4 || m == 0xFE;
  }

  private static String country(String code, String what) {
    if (code == null || !code.strip().matches("[A-Za-z]{2}")) throw new BizException(400, "COUNTRY_INVALID", "请选择" + what);
    return code.strip().toUpperCase(Locale.ROOT);
  }

  static String maskEmail(String email) {
    int at = email.indexOf('@');
    if (at <= 1) return "***" + email.substring(Math.max(0, at));
    return email.charAt(0) + "***" + email.substring(at);
  }

  // 审核用的写操作由处理器和后台服务调用（同一个事务）

  /** 通过（处理器调用，lk 是本事务锁住的认证单）：单子已通过、客户已认证（被禁用的保持禁用，但记下认证时刻，AC-02-59） */
  void markApproved(ReviewLock lk, long staffId, String staffName, boolean notify) {
    LocalDateTime now = ClockConfig.utc(clock);
    long applicationId = requireSubmitted(lk);
    jdbc.update("UPDATE kyc_application SET status = 'APPROVED', decided_at = ?, decided_by = ? WHERE id = ? AND status = 'SUBMITTED'", now, staffId,
        applicationId);
    long customerId = customerOf(applicationId);
    // 这一版填的居住国家回写客户（B2）；B2 之前的旧版本没存，保持原值。驳回、撤销不回写
    String residence = jdbc.queryForObject("SELECT residence_country FROM kyc_application WHERE id = ?", String.class, applicationId);
    // crm-a-batch#3（#144 审查 🟡4，防御性）："被禁用的保持禁用"在 UPDATE 里按当前值判（当前读），不依赖调用方先锁了客户行。
    // 现有入口 lockForReview 已先锁客户行，原来"先普通读再写"的写法在这个顺序下也不会冲掉禁用（#293 审查 🟡1）
    jdbc.update("UPDATE customer SET status = IF(status = ?, ?, ?), kyc_verified_at = ?, country_code = COALESCE(?, country_code), updated_by_type = 'SYSTEM',"
        + " updated_at = ? WHERE id = ?", Customers.DISABLED, Customers.DISABLED, Customers.ACTIVE, now, residence, now, customerId);
    // 本事务刚改过这一行：普通读也看得到自己写进去的值（InnoDB 自己的改动对本事务可见），不用再加锁读
    String status = jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, customerId);
    app.crm.customer.api.CustomerLocks.noteStatus(customerId, status); // 规则 15 #11：同步本事务存的客户状态（addNotice 用）
    if (notify) {
      Customers.Customer c = customers.get(customerId);
      notice(customerId, "E-05", "认证已通过", "Verification approved", "你的身份认证已通过，可以开户和入金。",
          "Your identity verification has been approved. You can now open a trading account and deposit.", now);
      mailer.send(TemplateKey.CUST_KYC_APPROVED, c.email(), MailVars.of().put("customerNo", CustomerNo.display(c.no())));
      // B6-10（说明书 32 的 E-05：销售、上级 IB 站内信）。销售看后台通知中心（参数由前端按语言拼）；上级 IB 只给打码名（MG-6、C162 不带客户号）
      if (c.salesId() != null) {
        staffNotices.add(c.salesId(), "CUSTOMER", "E-05", Map.of("customerNo", CustomerNo.display(c.no()), "result", "APPROVED"), "customer",
            String.valueOf(customerId), "E-05:kyc:" + applicationId + ":sales:" + c.salesId());
      }
      if (c.parentIbId() != null) {
        String masked = MaskedName.of(c.name(), c.email());
        notice(c.parentIbId(), "E-05", "名下客户认证已通过", "Referral verified", "名下客户 " + masked + " 的身份认证已通过。",
            "Your referral " + masked + " has been verified.", now);
      }
    }
  }

  /** 驳回（处理器调用）：写原因、累计次数、满 3 次锁住，发站内信 + 邮件 */
  void markRejected(ReviewLock lk, List<RejectItem> items, String summary, boolean notify) {
    LocalDateTime now = ClockConfig.utc(clock);
    // 认证单在锁审批单之前已锁住（lk），这里直接用锁住时读到的状态，再写子表（以前先写 kyc_reject_item 再锁单，死锁风险；"业务单先锁"）
    long applicationId = requireSubmitted(lk);
    jdbc.update("UPDATE kyc_application SET status = 'REJECTED', decided_at = ?, reject_count = reject_count + 1 WHERE id = ?", now, applicationId);
    for (RejectItem i : items) {
      jdbc.update("INSERT INTO kyc_reject_item (application_id, item, reason_code, reason_text, at_utc) VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE"
          + " reason_code = VALUES(reason_code), reason_text = VALUES(reason_text), at_utc = VALUES(at_utc)", applicationId, i.item(), i.reasonCode(),
          i.reasonText(), now);
    }
    long customerId = customerOf(applicationId);
    Integer count = jdbc.queryForObject("SELECT reject_count FROM kyc_application WHERE id = ?", Integer.class, applicationId);
    boolean lock = count != null && count >= LOCK_AFTER;
    if (lock) customers.setKycLocked(customerId, true);
    if (notify) {
      Customers.Customer c = customers.get(customerId);
      // 总原因由后端按中英分别生成（B2，前端不拼；审批中心传来的 summary 只记在审批单上）：逐项"项：原因（补充说明）"
      List<KycReject.Entry> entries = items.stream().map(i -> new KycReject.Entry(i.item(), i.reasonCode(), i.reasonText())).toList();
      String zh = KycReject.summary(entries, "zh", true);
      String en = KycReject.summary(entries, "en", true);
      notice(customerId, "E-06", "认证未通过", "Verification not approved", "认证没有通过：" + zh + "。请按门户上写明的原因重新提交。" + (lock ? "补件入口已关闭，请联系客服。" : ""),
          "Verification not approved: " + en + ". Please resubmit according to the reason shown in the portal." + (lock ? " Resubmission is closed; contact support." : ""),
          now);
      // 员工写的补充说明进客户邮件：TemplateText 先转义再按 VAR_MAX（reason 500）截断，和别的模板同一套（PR-③ 返工 🟡14）
      mailer.send(TemplateKey.CUST_KYC_REJECTED, c.email(), MailVars.of().put("customerNo", CustomerNo.display(c.no())).put("reason", zh, en));
      // B6-10（说明书 32 的 E-06：销售站内信带原因；上级 IB 不收）。同一认证单驳回只有一次，sourceKey 按认证单
      if (c.salesId() != null) {
        staffNotices.add(c.salesId(), "CUSTOMER", "E-06", Map.of("customerNo", CustomerNo.display(c.no()), "result", "REJECTED", "reason", zh,
            "reasonEn", en), "customer", String.valueOf(customerId),
            "E-06:kyc:" + applicationId + ":sales:" + c.salesId());
      }
    }
  }

  /** 锁住时这一单还是 SUBMITTED（并发驳回 / 通过只能有一个生效：后到的在 lockForReview 等锁，拿到锁时读到的已是新状态）；返回认证单号 */
  private static long requireSubmitted(ReviewLock lk) {
    if (!"SUBMITTED".equals(lk.status())) throw new BizException(409, "KYC_ALREADY_DECIDED", "这张认证单已经处理过了");
    return lk.applicationId();
  }

  /** 认证单的客户号（建好就不变）；没有这张单回 null */
  Long customerOfOrNull(long applicationId) {
    List<Long> l = jdbc.query("SELECT customer_id FROM kyc_application WHERE id = ?", (rs, i) -> rs.getLong(1), applicationId);
    return l.isEmpty() ? null : l.get(0);
  }

  long customerOf(long applicationId) {
    return jdbc.queryForObject("SELECT customer_id FROM kyc_application WHERE id = ?", Long.class, applicationId);
  }

  int rejectCount(long applicationId) {
    Integer n = jdbc.queryForObject("SELECT reject_count FROM kyc_application WHERE id = ?", Integer.class, applicationId);
    return n == null ? 0 : n;
  }

  void notice(long customerId, String event, String zh, String en, String bodyZh, String bodyEn, LocalDateTime now) {
    jdbc.update("INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at) VALUES (?,?,?,?,?,?,?)", customerId, event,
        zh, en, bodyZh, bodyEn, now);
  }
}
