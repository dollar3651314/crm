package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.http.Cookie;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 第 2 批：外部门户注册（说明书 01）。只经 HTTP 和库断言，不看实现类。
 * <p>覆盖 AC-01-01（注册成功：客户、两个钱包、协议、站内信、会话）、R-01-07（密码规则）、AC-01-56（验证码 60 秒 1 次）、
 * AC-01-51/52/53/54（推广链接最后一次为准、手填优先、码不存在按自然流量）、AC-01-55（不接受的国家拒绝）、
 * AC-01-58（同邮箱重复注册）、AC-01-60/66（错 5 次锁 15 分钟、锁住期间不再验密码）。
 * <p>B1 起编号对照按方案第 4 版改正（原来标成 AC-01-04 / AC-01-05 的两条其实是 R-01-07 / AC-01-56）；AC-01-04、AC-01-05、AC-01-58 并发、
 * G1 / G3 / G4 / G6 的新用例在 {@link PortalAuthB1Test}。
 */
class PortalRegisterTest extends PortalTestSupport {
  @Autowired
  PortalAuth auth;
  @Autowired
  PromoCodes promos;

  /** 一个能推广的 IB：客户 + 一条 level 1 的 ib_node + 推广码 */
  record Ib(long customerId, long nodeId, String code) {}

  Ib ib(String name) {
    String email = uniqueEmail(name);
    long customerId = seedVerifiedCustomer(email, PASSWORD, "TH", java.time.LocalDateTime.parse("2026-01-01T00:00:00"));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, NULL, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        customerId);
    long nodeId = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
    return new Ib(customerId, nodeId, promos.codeFor(nodeId));
  }

  Map<String, Object> reg(String email, String code, String password, String country) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", password);
    m.put("country", country);
    m.put("name", "张三");
    // D1（B2）：注册不再勾协议，不带 terms / risk
    return m;
  }

  String sendCode(String email) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register")).andExpect(status().isOk());
    return codeSentTo(email);
  }

  @Test
  @DisplayName("AC-01-01 注册成功：邮箱存小写、客户号、两个钱包 0.00、两份协议、欢迎站内信、会话 Cookie")
  void 注册成功() throws Exception {
    String email = uniqueEmail("Reg");
    String code = sendCode(email);
    var r = postJson("/api/portal/auth/register", reg(email.toUpperCase(), code, PASSWORD, "TH")).andExpect(status().isOk());
    JsonNode b = body(r);
    assertThat(b.get("customerNo").asString()).as("客户号是新格式（B0）：C + 11 个 Crockford Base32 字符、校验字符对").matches("C[0-9A-HJKMNP-TV-Z]{11}")
        .satisfies(n -> assertThat(app.crm.customer.api.CustomerNo.isNew(n)).isTrue());
    Cookie session = r.andReturn().getResponse().getCookie("crm_portal");
    assertThat(session).as("注册后直接登录（会话 Cookie）").isNotNull();

    Map<String, Object> c = jdbc.queryForMap("SELECT id, customer_no, email, email_lc, status, ref_source, parent_ib_id FROM customer WHERE email_lc = ?",
        email.toLowerCase());
    assertThat(c.get("email_lc")).isEqualTo(email.toLowerCase());
    assertThat(c.get("email")).isEqualTo(email.toUpperCase().strip());
    assertThat(c.get("status")).isEqualTo("REGISTERED");
    assertThat(c.get("ref_source")).isEqualTo("NATURAL");
    assertThat((Long) c.get("parent_ib_id")).isNull();
    long id = ((Number) c.get("id")).longValue();
    assertThat(jdbc.queryForList("SELECT kind, balance FROM wallet WHERE customer_id = ? ORDER BY kind", id)).hasSize(2)
        .allSatisfy(w -> assertThat(String.valueOf(w.get("balance"))).isEqualTo("0.00"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_agreement WHERE customer_id = ?", Integer.class, id))
        .as("D1（B2）：协议挪到 KYC 提交时签，注册不写协议记录（以前断言 2 条）").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-01'", Integer.class, id)).isEqualTo(1);
    // 验证码用过就作废，再拿它注册第二个邮箱不行
    String other = uniqueEmail("reg2");
    postJson("/api/portal/auth/code", Map.of("email", other, "purpose", "register")).andExpect(status().isOk());
    postJson("/api/portal/auth/register", reg(other, code, PASSWORD, "TH")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("CODE_INVALID"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, other.toLowerCase())).isZero();
  }

  @Test
  @DisplayName("R-01-07 密码至少 8 位、同时有字母和数字；不满足不建客户")
  void 密码规则() throws Exception {
    for (String weak : new String[] {"Ab1", "abcdefgh", "12345678"}) {
      String email = uniqueEmail("weak");
      String code = sendCode(email);
      postJson("/api/portal/auth/register", reg(email, code, weak, "TH")).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("PASSWORD_WEAK"));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase())).as(weak).isZero();
    }
  }

  @Test
  @DisplayName("AC-01-56 同一个邮箱 60 秒内只能发一封验证码，第二封 429 且不再发信")
  void 验证码60秒1次() throws Exception {
    String email = uniqueEmail("code");
    sendCode(email);
    int before = mailsTo(email).size();
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register")).andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("TOO_FREQUENT"));
    assertThat(mailsTo(email)).as("被限下的不发信").hasSize(before);
  }

  @Test
  @DisplayName("AC-01-51 AC-01-52 AC-01-53 推广链接最后一次为准、30 天内有效；手填的推广码优先于链接")
  void 推广码优先级() throws Exception {
    Ib first = ib("ib1");
    Ib second = ib("ib2");
    String token1 = promos.remember(first.code(), PORTAL_IP).orElseThrow();
    String token2 = promos.remember(second.code(), PORTAL_IP).orElseThrow();

    // 链接：先点 ib1 再点 ib2 → 算 ib2（最后一次为准）
    String email = uniqueEmail("promo");
    String code = sendCode(email);
    postJson("/api/portal/auth/register", reg(email, code, PASSWORD, "TH"), new Cookie("crm_promo", token2)).andExpect(status().isOk());
    Long parent = jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase());
    assertThat(parent).as("parent_ib_id 存 IB 的客户号（ib_node.customer_id），不是节点号").isEqualTo(second.customerId());
    assertThat(jdbc.queryForObject("SELECT ref_source FROM customer WHERE email_lc = ?", String.class, email.toLowerCase())).as("B1 来源：推广链接（Cookie）")
        .isEqualTo("PROMO_LINK");

    // 手填 ib1 + 链接 ib2 → 算 ib1（手填优先）
    String email2 = uniqueEmail("promo2");
    String code2 = sendCode(email2);
    Map<String, Object> body2 = reg(email2, code2, PASSWORD, "TH");
    body2.put("promoCode", first.code().toLowerCase());
    postJson("/api/portal/auth/register", body2, new Cookie("crm_promo", token2)).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE email_lc = ?", Long.class, email2.toLowerCase())).isEqualTo(first.customerId());
    assertThat(jdbc.queryForObject("SELECT promo_code FROM customer WHERE email_lc = ?", String.class, email2.toLowerCase())).isEqualTo(first.code());
    assertThat(jdbc.queryForObject("SELECT ref_source FROM customer WHERE email_lc = ?", String.class, email2.toLowerCase())).as("B1 来源：手填推广码")
        .isEqualTo("PROMO_CODE");

    // 30 天过去：链接不算了（AC-01-52）
    clock.set(T0.plus(java.time.Duration.ofDays(31)));
    String email3 = uniqueEmail("promo3");
    postJson("/api/portal/auth/code", Map.of("email", email3, "purpose", "register")).andExpect(status().isOk());
    postJson("/api/portal/auth/register", reg(email3, codeSentTo(email3), PASSWORD, "TH"), new Cookie("crm_promo", token1))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE email_lc = ?", Long.class, email3.toLowerCase())).isNull();
  }

  @Test
  @DisplayName("AC-01-54 推广码不存在按自然流量：照常注册，来源 NATURAL、没有上级")
  void 码不存在按自然流量() throws Exception {
    String email = uniqueEmail("natur");
    String code = sendCode(email);
    Map<String, Object> body = reg(email, code, PASSWORD, "TH");
    body.put("promoCode", "IB9999");
    postJson("/api/portal/auth/register", body, new Cookie("crm_promo", "not-a-real-token")).andExpect(status().isOk());
    Map<String, Object> c = jdbc.queryForMap("SELECT parent_ib_id, ref_source, promo_code FROM customer WHERE email_lc = ?", email.toLowerCase());
    assertThat((Long) c.get("parent_ib_id")).isNull();
    assertThat(c.get("ref_source")).isEqualTo("NATURAL");
    assertThat(c.get("promo_code")).isNull();
  }

  @Test
  @DisplayName("AC-01-55 不接受注册的国家直接拒绝，不建客户、不写会话")
  void 不接受的国家() throws Exception {
    String email = uniqueEmail("kp");
    String code = sendCode(email);
    postJson("/api/portal/auth/register", reg(email, code, PASSWORD, "KP")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("COUNTRY_EXCLUDED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_session s JOIN customer c ON c.id = s.customer_id WHERE c.email_lc = ?", Integer.class,
        email.toLowerCase())).isZero();
  }

  @Test
  @DisplayName("AC-01-58 同一个邮箱注册两次：第二次 EMAIL_TAKEN，客户只有一行")
  void 重复注册() throws Exception {
    String email = uniqueEmail("dup");
    postJson("/api/portal/auth/register", reg(email, sendCode(email), PASSWORD, "TH")).andExpect(status().isOk());
    // 邮箱已存在的检查在验证码之前：这次不消耗任何码，随便给一个也不会被当成验证码错误
    postJson("/api/portal/auth/register", reg(email, "000000", PASSWORD, "TH")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_TAKEN"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-01-60 AC-01-66 密码错 5 次锁 15 分钟：锁住期间对的密码也回 401 BAD_CREDENTIALS（和密码错同一句话），登录日志先 WRONG_PASSWORD 后 LOCKED；16 分钟后能登录")
  void 错误5次锁定() throws Exception {
    String email = uniqueEmail("lock");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", java.time.LocalDateTime.parse("2026-01-01T00:00:00"));
    for (int i = 0; i < 4; i++) {
      postJson("/api/portal/auth/login", Map.of("email", email, "password", "wrong-pass-1")).andExpect(status().isUnauthorized())
          .andExpect(jsonPath("$.code").value("BAD_CREDENTIALS"));
    }
    // Amos 2026-12-12 裁决 2：锁了也回 401，不告诉对方是密码错还是被锁
    String unified = "邮箱或密码错误，或尝试太多次请稍后再试";
    postJson("/api/portal/auth/login", Map.of("email", email, "password", "wrong-pass-1")).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("BAD_CREDENTIALS")).andExpect(jsonPath("$.message").value(unified));
    postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("BAD_CREDENTIALS")).andExpect(jsonPath("$.message").value(unified));
    assertThat(jdbc.queryForList("SELECT reason FROM customer_login_log WHERE customer_id = ? ORDER BY id", String.class, id))
        .containsSubsequence("WRONG_PASSWORD", "LOCKED");

    // 15 分钟后解锁
    clock.set(T0.plus(java.time.Duration.ofMinutes(16)));
    postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk());
  }
}
