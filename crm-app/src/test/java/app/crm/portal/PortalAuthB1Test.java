package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.error.BizException;
import app.crm.ib.api.PromoCodes;
import app.crm.identity.api.PortalAuth;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 第 2 批 B1（PR-③ 方案第 4 版 B1）：注册和登录的后端补丁。只经 HTTP / 门户接口和库断言。
 * <ul>
 *   <li>G1 / AC-01-01：按推广 Cookie 回推荐人打码名（不回邮箱、客户号、姓名原文）；</li>
 *   <li>AC-01-04：IB 的客户账号被禁用，推广码按无效、注册按自然流量；AC-01-05：已注册邮箱（大小写、首尾空格）发码回 EMAIL_TAKEN、不发信；</li>
 *   <li>G3 / AC-01-55：发码带不接受的国家 400、不建验证码记录；config 回名单和发码常量（D5 接口部分）；</li>
 *   <li>G4：CODE_INVALID 带 reason（WRONG / EXPIRED / USED_UP）；AC-01-58：验证码被另一请求用掉且邮箱已注册回 409（含真并发）；</li>
 *   <li>来源三种 + promoVia；G6：/me 的姓名、推荐人、客户经理、语言，切换语言；G12：注册、登录回应不带 salesId；D2：锁定和密码错回应一样。</li>
 * </ul>
 */
class PortalAuthB1Test extends PortalTestSupport {
  @Autowired
  PortalAuth auth;
  @Autowired
  PromoCodes promos;

  record Ib(long customerId, String email, String no, String code) {}

  Ib ib(String prefix, String name) {
    String email = uniqueEmail(prefix);
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    if (name != null) jdbc.update("UPDATE customer SET name = ? WHERE id = ?", name, id);
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, NULL, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", id);
    long node = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, id);
    String no = jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
    return new Ib(id, email, no, promos.codeFor(node));
  }

  Map<String, Object> reg(String email, String code) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "张三");
    m.put("terms", true);
    m.put("risk", true);
    return m;
  }

  String sendCode(String email) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    return codeSentTo(email);
  }

  Map<String, Object> row(String email) {
    return jdbc.queryForMap("SELECT id, ref_source, parent_ib_id, promo_code, portal_lang FROM customer WHERE email_lc = ?", email.toLowerCase());
  }

  int codeRows(String email) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ?", Integer.class, email.strip().toLowerCase());
  }

  // ---------------- G1 ----------------

  @Test
  @DisplayName("AC-01-01 按 Cookie 回推荐人打码名：R** + 推广码；没有 Cookie、失效的 Cookie 回空")
  void 推荐人打码名() throws Exception {
    Ib ib = ib("rina", "Rina Tan");
    Cookie promo = getAs("/api/portal/auth/promo?code=" + ib.code()).andReturn().getResponse().getCookie("crm_promo");
    assertThat(promo).isNotNull();
    getAs("/api/portal/auth/referrer", promo).andExpect(status().isOk()).andExpect(jsonPath("$.referrer").value("R**"))
        .andExpect(jsonPath("$.promoCode").value(ib.code()));
    getAs("/api/portal/auth/referrer").andExpect(status().isOk()).andExpect(jsonPath("$.referrer").isEmpty()).andExpect(jsonPath("$.promoCode").isEmpty());
    getAs("/api/portal/auth/referrer", new Cookie("crm_promo", "f".repeat(64))).andExpect(status().isOk()).andExpect(jsonPath("$.referrer").isEmpty());
    // 30 天后失效
    clock.set(T0.plus(Duration.ofDays(31)));
    getAs("/api/portal/auth/referrer", promo).andExpect(status().isOk()).andExpect(jsonPath("$.referrer").isEmpty());
  }

  @Test
  @DisplayName("G1 只回打码名、不回邮箱和客户号：回应里只有 referrer、promoCode 两个键，没有姓名原文、邮箱、客户号、内部 id")
  void 推荐人不回别的() throws Exception {
    Ib ib = ib("leakref", "Rina Tan");
    String token = promos.remember(ib.code(), PORTAL_IP).orElseThrow();
    String body = getAs("/api/portal/auth/referrer", new Cookie("crm_promo", token)).andExpect(status().isOk()).andReturn().getResponse()
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    JsonNode n = JSON.readTree(body);
    assertThat(n.propertyNames()).containsExactlyInAnyOrder("referrer", "promoCode");
    // 按字段值比（不在整段回应里找子串）：推广码是随机十六进制，客户 id 只有两位时会碰巧含它（问题索引 PR #90 那行，第 2 次在 PR #101）。
    // 两个字段都是字符串且值写死：打码名只能是"R**"，推广码只能是这位 IB 自己的码——比原来"不含某些子串"更严，别的东西塞不进来
    assertThat(n.get("referrer").isString()).isTrue();
    assertThat(n.get("promoCode").isString()).isTrue();
    assertThat(n.get("referrer").asString()).isEqualTo("R**");
    assertThat(n.get("promoCode").asString()).isEqualTo(ib.code());
    // 打码名本身也不能带姓名原文、邮箱、客户号、内部 id（推广码是 IB 公开发出去的码，回它是产品行为；它的值上面已按等于这位 IB 的码核对）
    for (String leak : List.of("Rina", "Tan", ib.email(), ib.email().toLowerCase(), ib.no(), app.crm.customer.api.CustomerNo.display(ib.no()),
        String.valueOf(ib.customerId()))) {
      assertThat(n.get("referrer").asString()).doesNotContain(leak);
    }
  }

  @Test
  @DisplayName("G1 注入：推荐人姓名带 RLO 控制字符、HTML 标签、全是符号，打码名只取第一个字母或数字（e** / i** / 邮箱首字母）")
  void 推荐人名注入() throws Exception {
    Map<String, String> want = new java.util.LinkedHashMap<>();
    want.put("‮evil", "e**");
    want.put("<img src=x onerror=alert(1)>", "i**");
    want.put("!!! ###", null);
    for (var e : want.entrySet()) {
      Ib ib = ib("inj", e.getKey());
      String token = promos.remember(ib.code(), PORTAL_IP).orElseThrow();
      String expect = e.getValue() != null ? e.getValue() : ib.email().substring(0, 1) + "**";
      String body = getAs("/api/portal/auth/referrer", new Cookie("crm_promo", token)).andExpect(status().isOk())
          .andExpect(jsonPath("$.referrer").value(expect)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(body).doesNotContain("‮").doesNotContain("<img").doesNotContain("\\u202e");
    }
  }

  @Test
  @DisplayName("G1 /referrer 按 IP 限次：带 Cookie 每分钟 30 次，第 31 次 429 带 Retry-After；不带 Cookie 的不计数")
  void 推荐人限次() throws Exception {
    Ib ib = ib("lim", "Lim");
    Cookie c = new Cookie("crm_promo", promos.remember(ib.code(), PORTAL_IP).orElseThrow());
    for (int i = 0; i < 40; i++) getAs("/api/portal/auth/referrer").andExpect(status().isOk());
    for (int i = 0; i < 30; i++) getAs("/api/portal/auth/referrer", c).andExpect(status().isOk());
    getAs("/api/portal/auth/referrer", c).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("TOO_FREQUENT"));
  }

  // ---------------- AC-01-04 ----------------

  @Test
  @DisplayName("AC-01-04 IB 的客户账号被禁用：推广码按无效（手填的、之前记下的 Cookie 都不算），注册按自然流量；/promo 回 ok:false、/referrer 回空")
  void 禁用的IB() throws Exception {
    Ib ib = ib("disib", "Dis");
    String token = promos.remember(ib.code(), PORTAL_IP).orElseThrow();
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", ib.customerId());

    String email = uniqueEmail("viadis");
    Map<String, Object> body = reg(email, sendCode(email));
    body.put("promoCode", ib.code());
    postJson("/api/portal/auth/register", body, new Cookie("crm_promo", token)).andExpect(status().isOk());
    Map<String, Object> c = row(email);
    assertThat(c.get("ref_source")).isEqualTo("NATURAL");
    assertThat(c.get("parent_ib_id")).isNull();
    assertThat(c.get("promo_code")).isNull();
    assertThat(mailsTo(ib.email())).as("禁用的 IB 不收新客户通知").isEmpty();

    getAs("/api/portal/auth/promo?code=" + ib.code()).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(false));
    getAs("/api/portal/auth/referrer", new Cookie("crm_promo", token)).andExpect(jsonPath("$.referrer").isEmpty());
    // 对照：解除禁用后又有效（证明上面是禁用造成的）
    jdbc.update("UPDATE customer SET status = 'REGISTERED' WHERE id = ?", ib.customerId());
    getAs("/api/portal/auth/referrer", new Cookie("crm_promo", token)).andExpect(jsonPath("$.referrer").value("D**"));
  }

  // ---------------- AC-01-05 ----------------

  @Test
  @DisplayName("AC-01-05 \" RINA@Example.com \"（大小写、首尾空格）发码：已注册回 409 EMAIL_TAKEN，不发信、不建验证码记录")
  void 已注册邮箱发码() throws Exception {
    String email = uniqueEmail("rina");
    seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    int before = mailsTo(email).size();
    postJson("/api/portal/auth/code", Map.of("email", " " + email.toUpperCase() + " ", "purpose", "register")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_TAKEN"));
    assertThat(mailsTo(email)).hasSize(before);
    assertThat(codeRows(email)).isZero();
  }

  // ---------------- G3 ----------------

  @Test
  @DisplayName("AC-01-55 发码带名单里的国家（KP、小写 mm、带空格的 US）：400 COUNTRY_EXCLUDED、没有验证码记录、不发信；国家写错 400 COUNTRY_INVALID；TH、不带国家照常发")
  void 发码带国家() throws Exception {
    for (String c : List.of("KP", "mm", " US ")) {
      String email = uniqueEmail("ex");
      postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", c)).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("COUNTRY_EXCLUDED"));
      assertThat(codeRows(email)).as(c).isZero();
      assertThat(mailsTo(email)).as(c).isEmpty();
    }
    String bad = uniqueEmail("bad");
    postJson("/api/portal/auth/code", Map.of("email", bad, "purpose", "register", "country", "K1")).andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("COUNTRY_INVALID"));
    assertThat(codeRows(bad)).isZero();
    String ok = uniqueEmail("okc");
    postJson("/api/portal/auth/code", Map.of("email", ok, "purpose", "register", "country", "TH")).andExpect(status().isOk())
        .andExpect(jsonPath("$.sent").value(true));
    assertThat(codeRows(ok)).isEqualTo(1);
    String none = uniqueEmail("noc");
    postJson("/api/portal/auth/code", Map.of("email", none, "purpose", "register")).andExpect(status().isOk());
    assertThat(codeRows(none)).isEqualTo(1);
  }

  @Test
  @DisplayName("G3 / D5 /config：不接受的国家（排好序，和配置一致，K-8 名单）、验证码 5 分钟有效、60 秒后可重发；不用登录")
  void 注册页常量() throws Exception {
    JsonNode b = body(getAs("/api/portal/auth/config").andExpect(status().isOk()));
    List<String> got = new ArrayList<>();
    b.get("excludedCountries").forEach(x -> got.add(x.asString()));
    List<String> k8 = new ArrayList<>(List.of("US,AT,BE,BG,HR,CY,CZ,DK,EE,FI,FR,DE,GR,HU,IE,IT,LV,LT,LU,MT,NL,PL,PT,RO,SK,SI,ES,SE,IS,LI,NO,KP,IR,MM".split(",")));
    java.util.Collections.sort(k8);
    assertThat(got).containsExactlyElementsOf(k8);
    assertThat(b.get("codeExpireMinutes").asInt()).isEqualTo(5);
    assertThat(b.get("resendSeconds").asInt()).isEqualTo(60);
    // AC-01-06：注册开着时原因是空串
    assertThat(b.get("registerPausedReason").asString()).isEmpty();
    assertThat(b.propertyNames()).containsExactlyInAnyOrder("excludedCountries", "codeExpireMinutes", "resendSeconds", "registerPausedReason");
  }

  // ---------------- G4 ----------------

  @Test
  @DisplayName("G4 CODE_INVALID 带 reason：码不对 WRONG、过期 EXPIRED、错满 5 次后再给对的 USED_UP、用过的 USED_UP、超过 64 个字符 WRONG（不算一次尝试）")
  void 验证码原因() throws Exception {
    String e1 = uniqueEmail("g4");
    String code = sendCode(e1);
    String wrong = code.equals("000000") ? "111111" : "000000";
    postJson("/api/portal/auth/register", reg(e1, wrong)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("CODE_INVALID"))
        .andExpect(jsonPath("$.reason").value("WRONG"));
    postJson("/api/portal/auth/register", reg(e1, "1".repeat(65))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("WRONG"));
    assertThat(jdbc.queryForObject("SELECT tries FROM customer_email_code WHERE email_lc = ?", Integer.class, e1.toLowerCase())).as("超长的不算一次").isEqualTo(1);
    for (int i = 0; i < 3; i++) postJson("/api/portal/auth/register", reg(e1, wrong)).andExpect(jsonPath("$.reason").value("WRONG"));
    postJson("/api/portal/auth/register", reg(e1, wrong)).andExpect(jsonPath("$.reason").value("USED_UP"));
    postJson("/api/portal/auth/register", reg(e1, code)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("USED_UP"));

    String e2 = uniqueEmail("g4exp");
    String c2 = sendCode(e2);
    clock.set(T0.plus(Duration.ofMinutes(6)));
    postJson("/api/portal/auth/register", reg(e2, c2)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("EXPIRED"));

    String e3 = uniqueEmail("g4none");
    postJson("/api/portal/auth/register", reg(e3, "123456")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("USED_UP"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc IN (?, ?, ?)", Integer.class, e1.toLowerCase(), e2.toLowerCase(),
        e3.toLowerCase())).isZero();
  }

  @Test
  @DisplayName("G4 找回密码：邮箱没注册和码不对回一样的 400 CODE_INVALID + WRONG（不泄露邮箱是否存在）")
  void 找回密码原因() throws Exception {
    String has = uniqueEmail("rs");
    seedVerifiedCustomer(has, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String none = uniqueEmail("rsnone");
    postJson("/api/portal/auth/code", Map.of("email", has, "purpose", "reset")).andExpect(status().isOk());
    postJson("/api/portal/auth/code", Map.of("email", none, "purpose", "reset")).andExpect(status().isOk());
    String c1 = codeSentTo(has);
    String w = c1.equals("000000") ? "111111" : "000000";
    JsonNode a = body(postJson("/api/portal/auth/reset-password", Map.of("email", has, "code", w, "password", "Portal-pass-10")).andExpect(status().isBadRequest()));
    // 没注册的邮箱也建了码记录（防探测，同一条路径）但不发信：把那条记录的哈希换成已知的码，验码通过后走到"找不到客户"那一支
    jdbc.update("UPDATE customer_email_code SET code_hash = ? WHERE email_lc = ? AND purpose = 'RESET'",
        app.crm.common.crypto.DocCrypto.sha256("246810".getBytes(java.nio.charset.StandardCharsets.UTF_8)), none.toLowerCase());
    JsonNode b = body(postJson("/api/portal/auth/reset-password", Map.of("email", none, "code", "246810", "password", "Portal-pass-10"))
        .andExpect(status().isBadRequest()));
    assertThat(a.get("code").asString()).isEqualTo("CODE_INVALID");
    assertThat(a.get("reason").asString()).isEqualTo("WRONG");
    assertThat(b.get("code").asString()).isEqualTo("CODE_INVALID");
    assertThat(b.get("reason").asString()).isEqualTo("WRONG");
    assertThat(a.get("message").asString()).isEqualTo(b.get("message").asString());
  }

  // ---------------- AC-01-58 ----------------

  @Test
  @DisplayName("AC-01-58 验证码已被另一请求用掉且邮箱已注册：回 409 EMAIL_TAKEN（先到的还在建客户时后到的等它，最多 3 秒）")
  void 码被用掉且已注册() throws Exception {
    String email = uniqueEmail("race");
    String code = sendCode(email);
    // 模拟先到的请求：已经把码验对用掉，过 300 毫秒才建好客户
    jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE email_lc = ?", java.sql.Timestamp.valueOf(LocalDateTime.ofInstant(T0, java.time.ZoneOffset.UTC)),
        email.toLowerCase());
    ExecutorService ex = Executors.newSingleThreadExecutor();
    try {
      Future<?> winner = ex.submit(() -> {
        Thread.sleep(300);
        seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
        return null;
      });
      postJson("/api/portal/auth/register", reg(email, code)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("EMAIL_TAKEN"));
      winner.get();
    } finally {
      ex.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isEqualTo(1);
  }

  @Test
  @DisplayName("AC-01-58 对照：码是很久以前用掉的、或错满 5 次作废的，邮箱也没注册——不等，直接 400 CODE_INVALID USED_UP")
  void 码用掉但没注册() throws Exception {
    String email = uniqueEmail("old");
    String code = sendCode(email);
    jdbc.update("UPDATE customer_email_code SET used_at = ? WHERE email_lc = ?", java.sql.Timestamp.valueOf(LocalDateTime.ofInstant(T0.minusSeconds(60),
        java.time.ZoneOffset.UTC)), email.toLowerCase());
    long t = System.nanoTime();
    postJson("/api/portal/auth/register", reg(email, code)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("USED_UP"));
    assertThat(Duration.ofNanos(System.nanoTime() - t)).as("不等先到的请求").isLessThan(Duration.ofSeconds(2));

    String e2 = uniqueEmail("burn");
    String c2 = sendCode(e2);
    jdbc.update("UPDATE customer_email_code SET tries = 5 WHERE email_lc = ?", e2.toLowerCase());
    long t2 = System.nanoTime();
    postJson("/api/portal/auth/register", reg(e2, c2)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("USED_UP"));
    assertThat(Duration.ofNanos(System.nanoTime() - t2)).isLessThan(Duration.ofSeconds(2));
  }

  @Test
  @DisplayName("AC-01-58 真并发：同一个邮箱、同一个码 6 个请求同时注册，恰好 1 个成功，其余都是 409 EMAIL_TAKEN（没有一个是\"验证码不对\"），客户只有一行")
  void 并发注册() throws Exception {
    String email = uniqueEmail("conc");
    String code = sendCode(email);
    int n = 6;
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService ex = Executors.newFixedThreadPool(n);
    List<Future<String>> fs = new ArrayList<>();
    try {
      for (int i = 0; i < n; i++) {
        fs.add(ex.submit(() -> {
          go.await();
          try {
            auth.register(new PortalAuth.Registration(email, code, PASSWORD, "TH", "张三", null, null, null, null), PORTAL_IP);
            return "OK";
          } catch (BizException e) {
            return e.status() + " " + e.code();
          }
        }));
      }
      go.countDown();
      List<String> results = new ArrayList<>();
      for (Future<String> f : fs) results.add(f.get());
      assertThat(results).filteredOn("OK"::equals).hasSize(1);
      assertThat(results).filteredOn(r -> !r.equals("OK")).containsOnly("409 EMAIL_TAKEN");
    } finally {
      ex.shutdownNow();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isEqualTo(1);
  }

  // ---------------- 来源三种 + promoVia ----------------

  @Test
  @DisplayName("来源三种：提交的码 + promoVia=LINK 记推广链接；提交的码不带 promoVia 记手填推广码；只有 Cookie 记推广链接；都没有记自然流量")
  void 来源三种() throws Exception {
    Ib ib = ib("src", "Src");
    String e1 = uniqueEmail("vialink");
    Map<String, Object> b1 = reg(e1, sendCode(e1));
    b1.put("promoCode", ib.code());
    b1.put("promoVia", "LINK");
    postJson("/api/portal/auth/register", b1).andExpect(status().isOk());
    assertThat(row(e1).get("ref_source")).isEqualTo("PROMO_LINK");
    assertThat(((Number) row(e1).get("parent_ib_id")).longValue()).isEqualTo(ib.customerId());

    String e2 = uniqueEmail("viacode");
    Map<String, Object> b2 = reg(e2, sendCode(e2));
    b2.put("promoCode", ib.code());
    postJson("/api/portal/auth/register", b2).andExpect(status().isOk());
    assertThat(row(e2).get("ref_source")).isEqualTo("PROMO_CODE");

    String e3 = uniqueEmail("viacookie");
    String token = promos.remember(ib.code(), PORTAL_IP).orElseThrow();
    postJson("/api/portal/auth/register", reg(e3, sendCode(e3)), new Cookie("crm_promo", token)).andExpect(status().isOk());
    assertThat(row(e3).get("ref_source")).isEqualTo("PROMO_LINK");

    String e4 = uniqueEmail("vianone");
    Map<String, Object> b4 = reg(e4, sendCode(e4));
    b4.put("promoVia", "LINK");
    postJson("/api/portal/auth/register", b4).andExpect(status().isOk());
    assertThat(row(e4).get("ref_source")).as("带 LINK 但没有码也没有 Cookie：自然流量").isEqualTo("NATURAL");
  }

  @Test
  @DisplayName("promoVia 只认 LINK：小写 link、CODE、空串、长串都 400 PROMO_VIA_INVALID，不建客户、不消耗验证码（改对再提交能成功）")
  void promoVia只认LINK() throws Exception {
    Ib ib = ib("via", "Via");
    String email = uniqueEmail("viabad");
    String code = sendCode(email);
    for (String v : List.of("link", "CODE", "", "LINK ", "L".repeat(200))) {
      Map<String, Object> b = reg(email, code);
      b.put("promoCode", ib.code());
      b.put("promoVia", v);
      postJson("/api/portal/auth/register", b).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PROMO_VIA_INVALID"));
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, email.toLowerCase())).isZero();
    Map<String, Object> ok = reg(email, code);
    ok.put("promoCode", ib.code());
    ok.put("promoVia", "LINK");
    postJson("/api/portal/auth/register", ok).andExpect(status().isOk());
  }

  // ---------------- G6 / G12 / 语言 ----------------

  @Test
  @DisplayName("G6 注册带 lang 记进 portal_lang；不带为空；EN、fr 回 400 LANG_INVALID 不建客户")
  void 注册语言() throws Exception {
    String e1 = uniqueEmail("lang");
    Map<String, Object> b = reg(e1, sendCode(e1));
    b.put("lang", "en");
    postJson("/api/portal/auth/register", b).andExpect(status().isOk());
    assertThat(row(e1).get("portal_lang")).isEqualTo("en");
    String e2 = uniqueEmail("nolang");
    postJson("/api/portal/auth/register", reg(e2, sendCode(e2))).andExpect(status().isOk());
    assertThat(row(e2).get("portal_lang")).isNull();
    for (String bad : List.of("EN", "fr", "")) {
      String e = uniqueEmail("badlang");
      Map<String, Object> bb = reg(e, sendCode(e));
      bb.put("lang", bad);
      postJson("/api/portal/auth/register", bb).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LANG_INVALID"));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, e.toLowerCase())).isZero();
    }
  }

  @Test
  @DisplayName("G6 /me：姓名、推荐人打码名、客户经理（销售姓名和邮箱；待分配、销售停用为空）、语言；切换语言要登录（401），只许 zh / en；只改自己的")
  void 我的() throws Exception {
    Ib ib = ib("meib", "Mei Lin");
    String email = uniqueEmail("me");
    Map<String, Object> b = reg(email, sendCode(email));
    b.put("promoCode", ib.code());
    b.put("name", "王五");
    Cookie s = postJson("/api/portal/auth/register", b).andExpect(status().isOk()).andReturn().getResponse().getCookie("crm_portal");
    long id = ((Number) row(email).get("id")).longValue();
    jdbc.update("UPDATE customer SET sales_id = NULL WHERE id = ?", id);
    JsonNode me = body(getAs("/api/portal/auth/me", s).andExpect(status().isOk()));
    assertThat(me.get("name").asString()).isEqualTo("王五");
    assertThat(me.get("referrer").asString()).isEqualTo("M**");
    assertThat(me.get("accountManager").isNull()).as("待分配").isTrue();
    assertThat(me.get("lang").isNull()).isTrue();
    assertThat(me.toString()).doesNotContain("Mei").doesNotContain(ib.email()).doesNotContain(ib.no());

    long sales = staff("客户经理 甲");
    jdbc.update("UPDATE customer SET sales_id = ? WHERE id = ?", sales, id);
    me = body(getAs("/api/portal/auth/me", s));
    assertThat(me.get("accountManager").get("name").asString()).isEqualTo("客户经理 甲");
    assertThat(me.get("accountManager").get("email").asString()).isEqualTo("客户经理.甲@example.test");
    assertThat(me.get("accountManager").propertyNames()).containsExactlyInAnyOrder("name", "email");
    jdbc.update("UPDATE staff SET status = 'DISABLED' WHERE id = ?", sales);
    try {
      assertThat(body(getAs("/api/portal/auth/me", s)).get("accountManager").isNull()).as("销售停用").isTrue();
    } finally {
      jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE id = ?", sales);
    }

    postJson("/api/portal/auth/lang", Map.of("lang", "en"), s).andExpect(status().isOk());
    assertThat(body(getAs("/api/portal/auth/me", s)).get("lang").asString()).isEqualTo("en");
    postJson("/api/portal/auth/lang", Map.of("lang", "zh")).andExpect(status().isUnauthorized());
    postJson("/api/portal/auth/lang", Map.of("lang", "ZH"), s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LANG_INVALID"));
    Map<String, Object> nul = new HashMap<>();
    nul.put("lang", null);
    postJson("/api/portal/auth/lang", nul, s).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LANG_INVALID"));
    assertThat(row(email).get("portal_lang")).isEqualTo("en");
    assertThat(jdbc.queryForObject("SELECT portal_lang FROM customer WHERE id = ?", String.class, ib.customerId())).as("别人的没动").isNull();
    // 自然流量：推荐人为空
    String nat = uniqueEmail("menat");
    Cookie s2 = postJson("/api/portal/auth/register", reg(nat, sendCode(nat))).andReturn().getResponse().getCookie("crm_portal");
    assertThat(body(getAs("/api/portal/auth/me", s2)).get("referrer").isNull()).isTrue();
  }

  @Test
  @DisplayName("G12 注册、登录回应只有 customerNo 和 next，不带 salesId 或任何 id")
  void 回应不带salesId() throws Exception {
    String email = uniqueEmail("nosales");
    JsonNode r = body(postJson("/api/portal/auth/register", reg(email, sendCode(email))).andExpect(status().isOk()));
    assertThat(r.propertyNames()).containsExactlyInAnyOrder("customerNo", "next");
    JsonNode l = body(postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk()));
    assertThat(l.propertyNames()).containsExactlyInAnyOrder("customerNo", "next");
  }

  @Test
  @DisplayName("D2 锁定和密码错的回应一样：状态码、code、message、键都一样（只有 traceId 每次不同）")
  void 锁定和密码错一样() throws Exception {
    String email = uniqueEmail("d2");
    seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    var first = postJson("/api/portal/auth/login", Map.of("email", email, "password", "wrong-pass-1")).andExpect(status().isUnauthorized()).andReturn();
    for (int i = 0; i < 4; i++) postJson("/api/portal/auth/login", Map.of("email", email, "password", "wrong-pass-1"));
    var locked = postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isUnauthorized()).andReturn();
    var nobody = postJson("/api/portal/auth/login", Map.of("email", uniqueEmail("nobody"), "password", PASSWORD)).andExpect(status().isUnauthorized()).andReturn();
    JsonNode a = strip(body(first));
    assertThat(strip(body(locked))).isEqualTo(a);
    assertThat(strip(body(nobody))).isEqualTo(a);
    assertThat(locked.getResponse().getHeaderNames()).containsExactlyInAnyOrderElementsOf(first.getResponse().getHeaderNames());
  }

  static JsonNode strip(JsonNode n) {
    var o = ((tools.jackson.databind.node.ObjectNode) n).deepCopy();
    o.remove("traceId");
    return o;
  }
}
