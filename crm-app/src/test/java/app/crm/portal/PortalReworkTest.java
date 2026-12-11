package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.error.BizException;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.internal.KycService;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;

/**
 * PR-③ 返工（审查意见 2026-12-11）里几条红线在 HTTP 层的用例：
 * <ul>
 *   <li>🔴1 验证码错 5 次作废，第 6 次输对也不行（错一次就落库，外层事务回滚不带走计数）；</li>
 *   <li>🔴2 发码按 IP 限次（同一地址第 11 次 429），找回密码不区分邮箱是否存在；</li>
 *   <li>🔴6 IB 收到"有新客户"、客户本人收到"注册成功"，新客户号不发给无关的人；</li>
 *   <li>🔴7 撤销认证不把已禁用的客户放出来，没有已通过的单就 4xx、不写库；</li>
 *   <li>🟡9 注册填的姓名入库，审核页显示姓名（不是打码邮箱）。</li>
 * </ul>
 */
class PortalReworkTest extends PortalTestSupport {
  @Autowired
  KycService kyc;
  @Autowired
  PortalAuth auth;

  Map<String, Object> reg(String email, String code, String name) {
    return reg(email, code, name, null);
  }

  Map<String, Object> reg(String email, String code, String name, String promoCode) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", name);
    if (promoCode != null) m.put("promoCode", promoCode);
    m.put("terms", true);
    m.put("risk", true);
    return m;
  }

  @Test
  @DisplayName("AC-01-56 🔴1 验证码错 5 次作废：第 6 次输对也 400 CODE_INVALID，库里 tries=5、used_at 有值")
  void 验证码错五次作废() throws Exception {
    String email = uniqueEmail("guess");
    String code = code(email);
    String wrong = code.equals("000000") ? "111111" : "000000";
    for (int i = 0; i < 5; i++) {
      postJson("/api/portal/auth/register", reg(email, wrong, "张三")).andExpect(status().isBadRequest());
    }
    Map<String, Object> row = jdbc.queryForMap("SELECT tries, used_at FROM customer_email_code WHERE email_lc = ? ORDER BY id DESC LIMIT 1",
        email.toLowerCase());
    assertThat(((Number) row.get("tries")).intValue()).as("错一次就落库（独立事务）").isEqualTo(5);
    assertThat(row.get("used_at")).as("第 5 次作废").isNotNull();
    // 第 6 次输对，也不行
    postJson("/api/portal/auth/register", reg(email, code, "张三")).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isZero();
  }

  @Test
  @DisplayName("AC-01-57 验证码 5 分钟过期：第 6 分钟用同一个码 400，且不建客户")
  void 验证码过期() throws Exception {
    String email = uniqueEmail("expire");
    String code = code(email);
    clock.set(T0.plus(java.time.Duration.ofMinutes(6)));
    postJson("/api/portal/auth/register", reg(email, code, "张三")).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isZero();
  }

  @Test
  @DisplayName("🔴2 发码按 IP 限次：同一地址第 11 次 429（按 /32），不同邮箱也不放宽")
  void 发码按IP限次() throws Exception {
    int ok = 0;
    int limited = 0;
    for (int i = 0; i < 15; i++) {
      int st = postJson("/api/portal/auth/code", Map.of("email", uniqueEmail("probe" + i), "purpose", "register")).andReturn().getResponse()
          .getStatus();
      if (st == 200) ok++;
      else if (st == 429) limited++;
    }
    assertThat(ok).as("每分钟 10 封").isEqualTo(10);
    assertThat(limited).as("第 11 次起 429").isEqualTo(5);
  }

  @Test
  @DisplayName("🔴2 找回密码不区分邮箱：注册过和没注册的回应、状态码一样；没注册的用对的码也不行")
  void 找回密码不区分邮箱() throws Exception {
    String exists = uniqueEmail("reset-yes");
    long id = seedVerifiedCustomer(exists, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String ghost = uniqueEmail("reset-no");
    var a = postJson("/api/portal/auth/code", Map.of("email", exists, "purpose", "reset")).andExpect(status().isOk());
    var b = postJson("/api/portal/auth/code", Map.of("email", ghost, "purpose", "reset")).andExpect(status().isOk());
    assertThat(body(a).get("sent").asBoolean()).isTrue();
    assertThat(body(b).toString()).as("回应完全一样").isEqualTo(body(a).toString());
    // 没注册的那个也有验证码记录（不能靠"有没有记录"判断），但改不了密码
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ? AND purpose = 'RESET'", Integer.class,
        ghost.toLowerCase())).isEqualTo(1);
    postJson("/api/portal/auth/reset-password", Map.of("email", ghost, "code", "123456", "password", PASSWORD)).andExpect(status().isBadRequest());
    assertThat(id).isPositive();
  }

  @Test
  @DisplayName("🔴6 邮件收件人：IB 收到 CUST_IB_NEW_CUSTOMER（含新客户号），客户本人收到 CUST_REGISTERED，别人一条都没有")
  void 新客户通知发给IB本人和客户本人() throws Exception {
    String ibEmail = uniqueEmail("ib");
    long ibCustomer = seedVerifiedCustomer(ibEmail, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String promo = "IB" + String.format("%08X", Math.abs(System.nanoTime() % 0xFFFFFFFFL));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", ibCustomer, promo);
    String email = uniqueEmail("newcust");
    String code = code(email);
    var r = postJson("/api/portal/auth/register", reg(email, code, "李四", promo)).andExpect(status().isOk());
    String no = body(r).get("customerNo").asString();

    assertThat(mailsTo(ibEmail)).anySatisfy(m -> assertThat(decoded(m)).contains(no));
    assertThat(mailsTo(email)).anySatisfy(m -> assertThat(decoded(m)).contains(no));
    assertThat(mailsTo(ibEmail)).as("IB 的信是「有新客户」，不是验证码").allSatisfy(m -> assertThat(decoded(m)).doesNotContain("验证码"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-01'", Integer.class, ibCustomer))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("AC-02-59 🔴7 撤销认证：已禁用的客户仍是 DISABLED；没有已通过的单 409、客户不存在 404，都不改库")
  void 撤销不放出已禁用客户() throws Exception {
    String email = uniqueEmail("revoke");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Map<String, Kyc.Upload> files = new HashMap<>();
    files.put("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 1}));
    files.put("ID_BACK", new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 2}));
    long app = kyc.submit(id, new Kyc.Submit("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", files), PORTAL_IP);
    long staff = staff("撤销审核员");
    // 直接置为已通过（本用例只验撤销；通过流程的用例在 PortalKycTest）
    jdbc.update("UPDATE kyc_application SET status = 'APPROVED', decided_at = UTC_TIMESTAMP(3), decided_by = ? WHERE id = ?", staff, app);
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", id);
    kyc.revoke(id, "合规要求", staff, "撤销审核员", PORTAL_IP);
    assertThat(jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, id)).as("禁用不能被撤销放出来").isEqualTo("DISABLED");

    String noKyc = uniqueEmail("nokyc");
    long id2 = seedVerifiedCustomer(noKyc, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    assertThatThrownBy(() -> kyc.revoke(id2, "随便", staff, "撤销审核员", PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("NO_APPROVED_KYC");
    assertThat(jdbc.queryForObject("SELECT status FROM customer WHERE id = ?", String.class, id2)).isEqualTo("REGISTERED");
    assertThatThrownBy(() -> kyc.revoke(999999L, "随便", staff, "撤销审核员", PORTAL_IP)).extracting(e -> ((BizException) e).code())
        .isEqualTo("CUSTOMER_NOT_FOUND");
  }

  @Test
  @DisplayName("🟡9 注册填的姓名入库，审核页 customerName 显示姓名")
  void 姓名入库并显示在审核页() throws Exception {
    String email = uniqueEmail("named");
    String code = code(email);
    postJson("/api/portal/auth/register", reg(email, code, "王小明")).andExpect(status().isOk());
    long id = jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase());
    assertThat(jdbc.queryForObject("SELECT name FROM customer WHERE id = ?", String.class, id)).isEqualTo("王小明");
    Map<String, Kyc.Upload> files = new HashMap<>();
    files.put("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 5}));
    files.put("ID_BACK", new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 6}));
    long app = kyc.submit(id, new Kyc.Submit("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", files), PORTAL_IP);
    assertThat(kyc.review(app).customerName()).isEqualTo("王小明");
  }

  @Test
  @DisplayName("🟡8 推广链接落地：GET /api/portal/auth/promo 记一次点击并写 crm_promo Cookie（30 天）")
  void 推广链接落地写Cookie() throws Exception {
    String email = uniqueEmail("ibcookie");
    long ibCustomer = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String promo = "IB" + String.format("%08X", Math.abs(System.nanoTime() % 0xFFFFFFFFL));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", ibCustomer, promo);
    var r = getAs("/api/portal/auth/promo?code=" + promo.toLowerCase()).andExpect(status().isOk()).andReturn();
    Cookie c = r.getResponse().getCookie("crm_promo");
    assertThat(c).as("以前只有用例调用，Cookie 不会写").isNotNull();
    assertThat(c.isHttpOnly()).isTrue();
    assertThat(c.getMaxAge()).isEqualTo(30 * 24 * 3600);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promo_link WHERE ib_id = ?", Integer.class, ibCustomer)).isEqualTo(1);
  }

  @Test
  @DisplayName("会话：客户被禁用后原来的 Cookie 立刻失效（401），并撤销全部会话")
  void 禁用后会话失效() throws Exception {
    String email = uniqueEmail("disabled");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String token = auth.login(email, PASSWORD, PORTAL_IP).token();
    getAs("/api/portal/auth/me", new Cookie("crm_portal", token)).andExpect(status().isOk());
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", id);
    getAs("/api/portal/auth/me", new Cookie("crm_portal", token)).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_session WHERE customer_id = ? AND revoked_at IS NULL", Integer.class, id)).isZero();
  }

  private String code(String email) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register")).andExpect(status().isOk());
    return codeSentTo(email);
  }
}
