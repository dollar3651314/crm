package app.crm.kyc.internal;

import app.crm.kyc.KycSamples;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.crypto.DocCrypto;
import app.crm.common.error.BizException;
import app.crm.identity.api.PortalAuth;
import app.crm.kyc.api.Kyc;
import app.crm.portal.PortalTestSupport;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

/**
 * 第 2 批：门户 KYC 提交（说明书 02、37）。
 * <p>覆盖 AC-02-01（提交成功：新版本 + 审批单 + 审计）、AC-02-04 / AC-37-03（证件有效期必填、文件类型和大小）、
 * AC-02-07（身份证正反两面、累计 3 次驳回锁补件、客服重置后可再交）、AC-37-01（18 岁边界）、AC-02-59（撤销认证回已注册）。
 * <p>审批的领取、30 分钟、权限在审批中心（第 1 批）和 {@code KycApprovalHandler}，这里直接调处理器用到的写回方法核对业务结果。
 */
class PortalKycTest extends PortalTestSupport {
  @Autowired
  PortalAuth auth;
  @Autowired
  KycService service;
  @Autowired
  DocCrypto crypto;

  long newCustomer() {
    return seedVerifiedCustomer(uniqueEmail("kyc"), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
  }

  Map<String, Kyc.Upload> files(String... kinds) {
    Map<String, Kyc.Upload> m = new LinkedHashMap<>();
    for (String k : kinds) m.put(k, new Kyc.Upload(k, "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, 4}));
    return m;
  }

  Kyc.Submit idCard(String birth, String expiry) {
    return KycSamples.of("ID_CARD", "110101199001011234", expiry, birth, "TH", "TH", files("ID_FRONT", "ID_BACK"));
  }

  @Test
  @DisplayName("AC-02-01 提交成功：新版本 SUBMITTED、建 KYC 审批单、写审计；再交一份 409")
  void 提交成功() throws Exception {
    long id = newCustomer();
    long appId = service.submit(id, idCard("1990-01-01", "2030-12-31"), PORTAL_IP);
    Map<String, Object> row = jdbc.queryForMap("SELECT version_no, status, doc_type, doc_no_last4, approval_no, doc_no_enc FROM kyc_application WHERE id = ?",
        appId);
    assertThat(((Number) row.get("version_no")).intValue()).isEqualTo(1);
    assertThat(row.get("status")).isEqualTo("SUBMITTED");
    assertThat(row.get("doc_no_last4")).isEqualTo("1234");
    byte[] enc = (byte[]) row.get("doc_no_enc");
    // 以前是 String.valueOf(byte[])（打印成 [B@…），永远不含证件号，等于没断言（PR-③ 返工 🟡13）
    assertThat(new String(enc, java.nio.charset.StandardCharsets.ISO_8859_1)).as("证件号加密存，不落明文").doesNotContain("110101199001011234");
    assertThat(crypto.decrypt(id, enc)).as("能用客户号解开，且就是原文").isEqualTo("110101199001011234");
    String approvalNo = String.valueOf(row.get("approval_no"));
    assertThat(jdbc.queryForObject("SELECT type FROM approval WHERE approval_no = ?", String.class, approvalNo)).isEqualTo("KYC");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_doc WHERE application_id = ?", Integer.class, appId)).as("B2：正反 + 自拍 + 地址证明").isEqualTo(4);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '提交认证' AND object_id = ?", Integer.class, String.valueOf(appId)))
        .isEqualTo(1);
    assertThatThrownBy(() -> service.submit(id, idCard("1990-01-01", "2030-12-31"), PORTAL_IP)).isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo("KYC_PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Integer.class, id)).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-37-01 18 岁边界：服务器日 2026-12-09，生日 2008-12-10 不行、2008-12-09 行")
  void 十八岁边界() throws Exception {
    long a = newCustomer();
    assertThatThrownBy(() -> service.submit(a, idCard("2008-12-10", "2030-12-31"), PORTAL_IP)).isInstanceOf(BizException.class)
        .extracting(e -> ((BizException) e).code()).isEqualTo("UNDER_18");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, a)).isZero();
    long b = newCustomer();
    assertThat(service.submit(b, idCard("2008-12-09", "2030-12-31"), PORTAL_IP)).isPositive();
  }

  @Test
  @DisplayName("AC-02-04 / AC-37-03 身份证有效期必填且不能过期；只收 jpg/png/pdf、不超过 10MB；身份证要正反两面")
  void 证件校验() throws Exception {
    long id = newCustomer();
    assertThatThrownBy(() -> service.submit(id, idCard("1990-01-01", null), PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("EXPIRY_REQUIRED");
    assertThatThrownBy(() -> service.submit(id, idCard("1990-01-01", "2026-12-08"), PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("DOC_EXPIRED");
    Kyc.Submit onlyFront = KycSamples.of("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", files("ID_FRONT"));
    assertThatThrownBy(() -> service.submit(id, onlyFront, PORTAL_IP)).extracting(e -> ((BizException) e).code()).isEqualTo("DOC_MISSING");
    Map<String, Kyc.Upload> gif = Map.of("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/gif", new byte[] {1}), "ID_BACK",
        new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0}));
    Kyc.Submit badType = KycSamples.of("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", gif);
    assertThatThrownBy(() -> service.submit(id, badType, PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("DOC_TYPE_UNSUPPORTED");
    byte[] big = new byte[10 * 1024 * 1024 + 1];
    Map<String, Kyc.Upload> huge = Map.of("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/jpeg", big), "ID_BACK",
        new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0}));
    Kyc.Submit tooBig = KycSamples.of("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", huge);
    assertThatThrownBy(() -> service.submit(id, tooBig, PORTAL_IP)).extracting(e -> ((BizException) e).code()).isEqualTo("DOC_TOO_LARGE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, id)).as("被拒的都不留单").isZero();
  }

  @Test
  @DisplayName("AC-02-07 累计 3 次驳回锁住补件入口：第 4 次提交 403 KYC_LOCKED，客服重置后能再交")
  void 三次驳回锁定() throws Exception {
    long id = newCustomer();
    for (int i = 1; i <= 3; i++) {
      // 第 2、3 次是补件：只重传被驳回的正面（B2 G5）
      long appId = service.submit(id, i == 1 ? idCard("1990-01-01", "2030-12-31") : KycSamples.resubmitFiles(files("ID_FRONT")), PORTAL_IP);
      service.markRejected(service.lockForReview(appId, service.customerOfOrNull(appId)), List.of(new Kyc.RejectItem("ID_FRONT", "UNREADABLE", "照片看不清")), "照片看不清", true);
      assertThat(jdbc.queryForObject("SELECT reject_count FROM kyc_application WHERE id = ?", Integer.class, appId)).isEqualTo(i);
      assertThat(jdbc.queryForObject("SELECT kyc_locked FROM customer WHERE id = ?", Boolean.class, id)).isEqualTo(i >= 3);
    }
    assertThatThrownBy(() -> service.submit(id, KycSamples.resubmitFiles(files("ID_FRONT")), PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("KYC_LOCKED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-06'", Integer.class, id)).isEqualTo(3);

    service.resetRejectCount(id, staff("客服小王"), "客服小王", PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT kyc_locked FROM customer WHERE id = ?", Boolean.class, id)).isFalse();
    assertThat(service.submit(id, KycSamples.resubmitFiles(files("ID_FRONT")), PORTAL_IP)).isPositive();
  }

  @Test
  @DisplayName("AC-02-59 通过后客户变 ACTIVE、记认证时刻；撤销认证回已注册、清掉认证时刻")
  void 通过与撤销() throws Exception {
    long id = newCustomer();
    long appId = service.submit(id, idCard("1990-01-01", "2030-12-31"), PORTAL_IP);
    service.markApproved(service.lockForReview(appId, service.customerOfOrNull(appId)), staff("审核员"), "审核员", true);
    Map<String, Object> c = jdbc.queryForMap("SELECT status, kyc_verified_at FROM customer WHERE id = ?", id);
    assertThat(c.get("status")).isEqualTo("ACTIVE");
    assertThat(c.get("kyc_verified_at")).isNotNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-05'", Integer.class, id)).isEqualTo(1);
    // 客户收到通过邮件（第 2 批的客户邮件模板在代码里，不在模板表）
    assertThat(mailsTo(jdbc.queryForObject("SELECT email FROM customer WHERE id = ?", String.class, id))).isNotEmpty();

    service.revoke(id, "证件是别人的", staff("审核员"), "审核员", PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, id)).isEqualTo("REGISTERED");
    assertThat(jdbc.queryForObject("SELECT kyc_verified_at FROM customer WHERE id = ?", java.sql.Timestamp.class, id)).isNull();
    assertThatThrownBy(() -> service.revoke(id, " ", staff("审核员"), "审核员", PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("REASON_REQUIRED");
  }

  @Test
  @DisplayName("AC-02-01（门户页）没交过显示 NONE 可编辑；交过显示 SUBMITTED 不可改；未登录 401")
  void 门户页面状态() throws Exception {
    String email = uniqueEmail("kykpage");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String token = auth.login(email, PASSWORD, PORTAL_IP).token();
    Cookie session = new Cookie("crm_portal", token);

    getAs("/api/portal/kyc", session).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NONE"))
        .andExpect(jsonPath("$.canEdit").value(true));

    Map<String, String> params = new HashMap<>();
    params.put("docType", "ID_CARD");
    params.put("docNo", "110101199001011234");
    params.put("expiry", "2030-12-31");
    params.put("birthDate", "1990-01-01");
    params.put("country", "TH");
    params.put("nationality", "TH");
    params.put("fullName", KycSamples.NAME);
    params.put("address", KycSamples.ADDRESS);
    params.put("phone", KycSamples.PHONE);
    params.put("terms", Kyc.AGREEMENTS.get("TERMS"));
    params.put("risk", Kyc.AGREEMENTS.get("RISK"));
    Map<String, MockMultipartFile> uploads = Map.of("front", new MockMultipartFile("front", "front.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3}),
        "back", new MockMultipartFile("back", "back.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 4, 5, 6}),
        "selfie", new MockMultipartFile("selfie", "selfie.jpg", "image/jpeg", KycSamples.jpeg(16)),
        "addressProof", new MockMultipartFile("addressProof", "addr.pdf", "application/pdf", "%PDF-1.4 x".getBytes()));
    postMultipart("/api/portal/kyc", params, uploads, session).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUBMITTED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Integer.class, id)).isEqualTo(1);
    getAs("/api/portal/kyc", session).andExpect(jsonPath("$.status").value("SUBMITTED")).andExpect(jsonPath("$.canEdit").value(false));
    getAs("/api/portal/kyc").andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("AC-37-01 生日格式不对、未来日期都拒（不许靠填错混过去）")
  void 生日格式() throws Exception {
    long id = newCustomer();
    assertThatThrownBy(() -> service.submit(id, idCard("1990/01/01", "2030-12-31"), PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("BIRTHDAY_INVALID");
    assertThatThrownBy(() -> service.submit(id, idCard(LocalDate.now().plusYears(1).toString(), "2030-12-31"), PORTAL_IP))
        .extracting(e -> ((BizException) e).code()).isEqualTo("BIRTHDAY_INVALID");
    Kyc.Submit shortNo = KycSamples.of("ID_CARD", "12", "2030-12-31", "1990-01-01", "TH", "TH", files("ID_FRONT", "ID_BACK"));
    assertThatThrownBy(() -> service.submit(id, shortNo, PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("DOC_NO_INVALID");
  }
}
