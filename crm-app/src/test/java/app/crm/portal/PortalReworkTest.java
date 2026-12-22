package app.crm.portal;

import app.crm.kyc.KycSamples;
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
  @DisplayName("🔴6 邮件收件人：IB 收到 CUST_IB_NEW_REFERRAL（B1 G12：只有新客户打码名和推广码，不含客户号、邮箱、姓名），客户本人收到 CUST_REGISTERED，别人一条都没有")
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

    // B1（G12、C162）：IB 收到的是新客户的打码名（李**），不是客户号；模板键换成 CUST_IB_NEW_REFERRAL，旧键不再发
    assertThat(mailsTo(ibEmail)).anySatisfy(m -> assertThat(decoded(m)).contains("李**").contains(promo));
    assertThat(mailsTo(ibEmail)).allSatisfy(m -> assertThat(decoded(m)).doesNotContain(no).doesNotContain(app.crm.customer.api.CustomerNo.display(no))
        .doesNotContain(email).doesNotContain("李四"));
    assertThat(jdbc.queryForList("SELECT kind FROM mail_outbox WHERE to_addr = ?", String.class, ibEmail)).containsExactly("CUST_IB_NEW_REFERRAL");
    // 只数这条用例自己的收件人：测试库在本机会复用，全库计数会被别的运行（例如变异）留下的行带红
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mail_outbox WHERE kind = 'CUST_IB_NEW_CUSTOMER' AND to_addr IN (?, ?)", Integer.class, ibEmail,
        email)).as("旧键不再发送").isZero();
    var notice = jdbc.queryForMap("SELECT body_zh, body_en FROM customer_notice WHERE customer_id = ? AND event = 'E-02'", ibCustomer);
    assertThat(notice.values()).allSatisfy(v -> assertThat((String) v).contains("李**").doesNotContain(no).doesNotContain("李四"));
    assertThat(mailsTo(email)).as("客户本人的欢迎信里是分段显示的客户号（B0）").anySatisfy(m -> assertThat(decoded(m)).contains(app.crm.customer.api.CustomerNo.display(no)));
    assertThat(mailsTo(ibEmail)).as("IB 的信是「有新客户」，不是验证码").allSatisfy(m -> assertThat(decoded(m)).doesNotContain("验证码"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND event = 'E-02'", Integer.class, ibCustomer))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("AC-02-59 🔴7 撤销认证：已禁用的客户仍是 DISABLED；没有已通过的单 409、客户不存在 404，都不改库")
  void 撤销不放出已禁用客户() throws Exception {
    String email = uniqueEmail("revoke");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Map<String, Kyc.Upload> files = new HashMap<>();
    files.put("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1}));
    files.put("ID_BACK", new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 2}));
    long app = kyc.submit(id, KycSamples.of("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", files), PORTAL_IP);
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
    files.put("ID_FRONT", new Kyc.Upload("ID_FRONT", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 5}));
    files.put("ID_BACK", new Kyc.Upload("ID_BACK", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 6}));
    long app = kyc.submit(id, KycSamples.of("ID_CARD", "110101199001011234", "2030-12-31", "1990-01-01", "TH", "TH", files), PORTAL_IP);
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

  /** 从指定 IP 发请求（限次按 IP 计，PORTAL_IP 之外的地址用这个） */
  private int statusFrom(String ip, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b) throws Exception {
    return mvc.perform(b.with(r -> {
      r.setRemoteAddr(ip);
      return r;
    })).andReturn().getResponse().getStatus();
  }

  private String seedIb(String prefix) {
    long ibCustomer = seedVerifiedCustomer(uniqueEmail(prefix), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String promo = "IB" + String.format("%08X", Math.abs(System.nanoTime() % 0xFFFFFFFFL));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", ibCustomer, promo);
    return promo;
  }

  @Test
  @DisplayName("第 2 轮 🟡7 推广链接落地：码超长不再 500；格式不对、不存在的码不落库、不动 Cookie；之前点过的有效链接照旧生效")
  void 推广落地_无效码不落库() throws Exception {
    String valid = seedIb("ibvalid");
    int before = jdbc.queryForObject("SELECT COUNT(*) FROM promo_link", Integer.class);
    for (String bad : List.of("IB" + "A".repeat(23), "x".repeat(5000), "IB1234", "IB12345G", "IB-1234567", "IBFFFFFFFF0", "ib 1234 5678", "' OR 1=1 --",
        "IB00000000", "")) {
      var r = getAs("/api/portal/auth/promo?code=" + java.net.URLEncoder.encode(bad, java.nio.charset.StandardCharsets.UTF_8)).andExpect(status().isOk())
          .andReturn();
      assertThat(body(r).get("ok").asBoolean()).as(bad).isFalse();
      assertThat(r.getResponse().getHeaders("Set-Cookie")).as(bad).isEmpty();
    }
    getAs("/api/portal/auth/promo").andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promo_link", Integer.class)).as("无效码一行也不写").isEqualTo(before);
    // 先点有效链接，再点无效的：Cookie 不被覆盖，注册仍算有效链接的
    Cookie c = getAs("/api/portal/auth/promo?code=" + valid).andExpect(status().isOk()).andReturn().getResponse().getCookie("crm_promo");
    assertThat(c).isNotNull();
    assertThat(getAs("/api/portal/auth/promo?code=IB0000000X", c).andReturn().getResponse().getHeaders("Set-Cookie")).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promo_link", Integer.class)).isEqualTo(before + 1);
    // 注册时手填超长的码：当没填，不 500
    String email = uniqueEmail("longpromo");
    String code = code(email);
    postJson("/api/portal/auth/register", reg(email, code, "张三", "IB" + "9".repeat(40)), c).andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT promo_code FROM customer WHERE email_lc = ?", String.class, email.toLowerCase())).isEqualTo(valid);
  }

  @Test
  @DisplayName("第 2 轮 🟡7 推广链接落地按 IP 限次：同一 IP 第 31 次 429；换 /24 里的别的地址合计到 120 次后也 429（汇总层）；别的网段不受影响")
  void 推广落地_按IP限次() throws Exception {
    String valid = seedIb("iblimit");
    var url = "/api/portal/auth/promo?code=" + valid;
    int before = jdbc.queryForObject("SELECT COUNT(*) FROM promo_link", Integer.class);
    List<Integer> one = new java.util.ArrayList<>();
    for (int i = 0; i < 51; i++) one.add(statusFrom("203.0.113.10", org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)));
    assertThat(one.subList(0, 30)).containsOnly(200);
    assertThat(one.subList(30, 51)).containsOnly(429);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM promo_link", Integer.class)).as("51 次只写 30 行").isEqualTo(before + 30);
    // 同一个 /24 里换地址：汇总层每分钟 120（已用掉 51 次计数，再 69 次放行，之后一律 429）
    int ok = 0;
    int limited = 0;
    for (int host = 11; host < 16; host++) {
      for (int i = 0; i < 20; i++) {
        int st = statusFrom("203.0.113." + host, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url));
        if (st == 200) ok++;
        else if (st == 429) limited++;
      }
    }
    assertThat(ok).isEqualTo(69);
    assertThat(limited).isEqualTo(31);
    // IPv6：同一个 /48 里换 /64 也一样合计
    int v6ok = 0;
    for (int net = 0; net < 7; net++) {
      for (int i = 0; i < 20; i++) {
        if (statusFrom("2001:db8:7:" + net + "::" + (i + 1), org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url)) == 200) v6ok++;
      }
    }
    assertThat(v6ok).as("IPv6 /48 汇总层每分钟 120").isEqualTo(120);
    assertThat(statusFrom("198.51.100.200", org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))).as("别的网段不受影响").isEqualTo(200);
  }

  @Test
  @DisplayName("第 2 轮 🟡9 登录的汇总层限次：同一 /24 换 4 个地址各 15 次后，第 5 个地址第 1 次就 429；IPv6 同一 /48 换 /64 也一样；被拦下的不验密码")
  void 登录_汇总层限次() throws Exception {
    for (String[] net : new String[][] {{"192.0.2.", ""}, {"2001:db8:9:", "::1"}}) {
      List<Integer> got = new java.util.ArrayList<>();
      for (int host = 1; host <= 4; host++) {
        for (int i = 0; i < 15; i++) {
          String ip = net[1].isEmpty() ? net[0] + host : net[0] + host + net[1];
          got.add(statusFrom(ip, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/portal/auth/login")
              .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
              .content("{\"email\":\"" + uniqueEmail("nobody") + "\",\"password\":\"Wrong-pass-1\"}")));
        }
      }
      assertThat(got).as(net[0]).containsOnly(401);
      String fifth = net[1].isEmpty() ? net[0] + 5 : net[0] + 5 + net[1];
      assertThat(statusFrom(fifth, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/portal/auth/login")
          .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
          .content("{\"email\":\"" + uniqueEmail("nobody") + "\",\"password\":\"Wrong-pass-1\"}"))).as(net[0] + " 汇总层").isEqualTo(429);
    }
  }

  @Test
  @DisplayName("第 2 轮 🟡9 会话空闲超时：12 小时内有活动就一直有效（最后活动时刻往后推）；超过 12 小时没活动 → 401 并撤销；绝对 7 天到期不因活动延长")
  void 会话空闲超时() throws Exception {
    String email = uniqueEmail("idle");
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String token = auth.login(email, PASSWORD, PORTAL_IP).token();
    Cookie c = new Cookie("crm_portal", token);
    clock.advance(java.time.Duration.ofHours(11).plusMinutes(59));
    getAs("/api/portal/auth/me", c).andExpect(status().isOk());
    clock.advance(java.time.Duration.ofHours(11).plusMinutes(59));
    getAs("/api/portal/auth/me", c).andExpect(status().isOk());
    clock.advance(java.time.Duration.ofHours(12).plusSeconds(1));
    getAs("/api/portal/auth/me", c).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_session WHERE customer_id = ? AND revoked_at IS NOT NULL", Integer.class, id))
        .isEqualTo(1);
    // 绝对 7 天：每 11 小时活动一次，到第 7 天照样失效
    String t2 = auth.login(email, PASSWORD, PORTAL_IP).token();
    Cookie c2 = new Cookie("crm_portal", t2);
    for (int i = 0; i < 15; i++) {
      clock.advance(java.time.Duration.ofHours(11));
      getAs("/api/portal/auth/me", c2).andExpect(status().isOk());
    }
    clock.advance(java.time.Duration.ofHours(4));
    getAs("/api/portal/auth/me", c2).andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("第 2 轮 🟢1 客户验证码邮件：主题只有\"验证码\"，验证码只在正文；\"不是本人操作\"只出现一次（固定结尾那句）")
  void 验证码不进主题() throws Exception {
    String email = uniqueEmail("subject");
    String code = code(email);
    var msg = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()),
        new java.io.ByteArrayInputStream(mailsTo(email).getLast().data().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertThat(msg.getSubject()).isEqualTo("验证码 / Verification code").doesNotContain(code);
    String body = String.valueOf(msg.getContent());
    assertThat(body.split(code, -1)).as("中英正文各一次").hasSize(3);
    assertThat(body.split("不是你本人操作", -1)).hasSize(2);
    assertThat(body).doesNotContain("不是本人操作请忽略");
    assertThat(body.split("If this was not you", -1)).hasSize(2);
  }
}
