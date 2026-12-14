package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.CustomerNo;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.RecordComponent;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;

/**
 * 编号泄露契约测试（C162；PR-③ 方案 6.3.3；B0 建骨架，B1、B2 扩）。
 *
 * <p>造三个客户（IB、走 IB 推广链接注册的 A、自然注册的 B），把门户的<b>每一个</b>接口都调一遍（每个至少一次正常、一次出错），
 * 再扫全部响应体、响应头（{@code Location}、{@code Set-Cookie}、{@code X-Trace-Id}、{@code X-Crm-*}）、发给这三人的邮件和站内信。出现下面任何一种就红：
 * <ol>
 *   <li>JSON 键是 {@code id} 或以 {@code Id} 结尾（内部自增 id）；{@code traceId} 例外，但值必须是随机 UUID；</li>
 *   <li>"类型-日期-序号"格式的编号（旧客户号 {@code KH-261209-000001}、所有 DocNo 单号）——看两个就能推出量；</li>
 *   <li>不是本人的客户号（新格式按分段和不分段两种写法都认）。</li>
 * </ol>
 * 门户接口清单从 Spring 的路由表里取：新加的 {@code /api/portal/**} 接口没写进这里的调用就红，防止以后漏扫。
 *
 * <p><b>已知还没修的</b>（{@link #PENDING}）：方案里排在 B1、B2 修。它们必须<b>仍然出现</b>，修掉以后这里也会红，逼着把这一行删掉——
 * 这张表只会变短。不是放宽：B0 之前没有这条测试。
 */
class ExternalIdLeakContractTest extends PortalTestSupport {
  /** 方案已排期的已知问题：键 → 在哪个 PR 修 */
  static final Map<String, String> PENDING = Map.of(
      "KEY POST /api/portal/auth/register salesId", "B1（G12 去掉 salesId）",
      "KEY POST /api/portal/auth/login salesId", "B1（G12 去掉 salesId）",
      "KEY POST /api/portal/kyc applicationId", "B2（去掉 applicationId）",
      "OTHER_NO mail→IB", "B1（IB 新客户通知改打码名、新模板键）",
      "OTHER_NO notice→IB", "B1（IB 新客户站内信改打码名）");

  /** 类型-日期-序号：旧客户号和所有 DocNo 单号（前后不能紧挨字母数字） */
  static final Pattern SEQUENTIAL = Pattern.compile("(?<![A-Za-z0-9])[A-Z]{2,3}-\\d{6}-\\d{6,}(?![0-9])");

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mappings;

  /** 记下来的响应：调用名（方法 + 路径）、属于谁（本人客户 id，没有就 null）、是不是出错的那次调用、响应 */
  record Call(String endpoint, Long self, boolean errorCase, MockHttpServletResponse res) {}

  final List<Call> calls = new ArrayList<>();

  /** 正常调用 */
  ResultActions call(String endpoint, Long self, ResultActions a) throws Exception {
    calls.add(new Call(endpoint, self, false, a.andReturn().getResponse()));
    return a;
  }

  /** 出错的调用（4xx、{@code ok:false}，或没有会话）：错误回应里也不能带编号 */
  ResultActions err(String endpoint, Long self, ResultActions a) throws Exception {
    calls.add(new Call(endpoint, self, true, a.andReturn().getResponse()));
    return a;
  }

  Map<String, Object> reg(String email, String code) {
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", code);
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "编号契约");
    m.put("terms", true);
    m.put("risk", true);
    return m;
  }

  long idOf(String email) {
    return jdbc.queryForObject("SELECT id FROM customer WHERE email_lc = ?", Long.class, email.toLowerCase(Locale.ROOT));
  }

  String noOf(long id) {
    return jdbc.queryForObject("SELECT customer_no FROM customer WHERE id = ?", String.class, id);
  }

  @Test
  @DisplayName("C162 B0 编号泄露契约：门户每个接口（正常 + 出错）、响应头、邮件、站内信里没有内部 id、日期序号编号、别人的客户号")
  void 对外不出现可推算的编号() throws Exception {
    // IB（已认证客户 + IB 节点）
    String ibEmail = uniqueEmail("leak-ib");
    long ib = seedVerifiedCustomer(ibEmail, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    String promo = "IB" + String.format("%08X", Math.abs(System.nanoTime() % 0xFFFFFFFFL));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, ?, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", ib, promo);

    // 推广链接落地：有效码写 Cookie，无效码 {ok:false}
    var landing = call("GET /api/portal/auth/promo", null, getAs("/api/portal/auth/promo?code=" + promo)).andExpect(status().isOk());
    Cookie promoCookie = landing.andReturn().getResponse().getCookie("crm_promo");
    assertThat(promoCookie).isNotNull();
    err("GET /api/portal/auth/promo", null, getAs("/api/portal/auth/promo?code=IBNOTEXIST1"));

    // A：走推广链接注册（先一次错码，再成功）
    String aEmail = uniqueEmail("leak-a");
    err("POST /api/portal/auth/code", null, postJson("/api/portal/auth/code", Map.of("email", "not-an-email", "purpose", "register")))
        .andExpect(status().isBadRequest());
    assertThat(mailsTo("not-an-email")).as("邮箱不对：没发信").isEmpty();
    call("POST /api/portal/auth/code", null, postJson("/api/portal/auth/code", Map.of("email", aEmail, "purpose", "register"))).andExpect(status().isOk());
    String aCode = codeSentTo(aEmail);
    String wrong = aCode.equals("000000") ? "111111" : "000000";
    err("POST /api/portal/auth/register", null, postJson("/api/portal/auth/register", reg(aEmail, wrong), promoCookie)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, aEmail.toLowerCase(Locale.ROOT))).as("错码：没建客户").isZero();
    var regA = postJson("/api/portal/auth/register", reg(aEmail, aCode), promoCookie).andExpect(status().isOk());
    long a = idOf(aEmail);
    call("POST /api/portal/auth/register", a, regA);
    Cookie sessionA = regA.andReturn().getResponse().getCookie("crm_portal");

    // B：自然注册（另一个客户，A 的响应里不能出现 B 的号，反之亦然）
    String bEmail = uniqueEmail("leak-b");
    postJson("/api/portal/auth/code", Map.of("email", bEmail, "purpose", "register")).andExpect(status().isOk());
    var regB = postJson("/api/portal/auth/register", reg(bEmail, codeSentTo(bEmail))).andExpect(status().isOk());
    long b = idOf(bEmail);
    call("POST /api/portal/auth/register", b, regB);
    Cookie sessionB = regB.andReturn().getResponse().getCookie("crm_portal");

    // 会话类
    call("GET /api/portal/auth/me", a, getAs("/api/portal/auth/me", sessionA)).andExpect(status().isOk());
    call("GET /api/portal/auth/me", b, getAs("/api/portal/auth/me", sessionB)).andExpect(status().isOk());
    err("GET /api/portal/auth/me", null, getAs("/api/portal/auth/me")).andExpect(status().isUnauthorized());
    call("GET /api/portal/auth/session", a, getAs("/api/portal/auth/session", sessionA)).andExpect(status().isNoContent());
    err("GET /api/portal/auth/session", null, getAs("/api/portal/auth/session")).andExpect(status().isUnauthorized());

    // KYC
    call("GET /api/portal/kyc", a, getAs("/api/portal/kyc", sessionA)).andExpect(status().isOk());
    err("GET /api/portal/kyc", null, getAs("/api/portal/kyc")).andExpect(status().isUnauthorized());
    Map<String, String> params = new HashMap<>();
    params.put("docType", "ID_CARD");
    params.put("docNo", "110101199001017788");
    params.put("expiry", "2030-12-31");
    params.put("birthDate", "1990-01-01");
    params.put("country", "TH");
    params.put("nationality", "TH");
    Map<String, MockMultipartFile> uploads = Map.of(
        "front", new MockMultipartFile("front", "front.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3}),
        "back", new MockMultipartFile("back", "back.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 4, 5, 6}));
    Map<String, String> bad = new HashMap<>(params);
    bad.put("birthDate", "2020-01-01");
    err("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", bad, uploads, sessionA)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Integer.class, a)).as("未满 18：没建 KYC 单").isZero();
    call("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", params, uploads, sessionA)).andExpect(status().isOk());
    call("GET /api/portal/kyc", a, getAs("/api/portal/kyc", sessionA)).andExpect(status().isOk());

    // 登录（错一次、对一次）
    err("POST /api/portal/auth/login", null, postJson("/api/portal/auth/login", Map.of("email", aEmail, "password", "Wrong-pass-1")))
        .andExpect(status().isUnauthorized());
    assertThat(calls.getLast().res().getCookie("crm_portal")).as("密码错：没发会话").isNull();
    var loginA = call("POST /api/portal/auth/login", a, postJson("/api/portal/auth/login", Map.of("email", aEmail, "password", PASSWORD)))
        .andExpect(status().isOk());
    Cookie sessionA2 = loginA.andReturn().getResponse().getCookie("crm_portal");

    // 找回密码（错码一次、对一次）：发码间隔 60 秒，拨到 2 分钟后
    clock.set(T0.plusSeconds(120));
    postJson("/api/portal/auth/code", Map.of("email", aEmail, "purpose", "reset")).andExpect(status().isOk());
    String resetCode = codeSentTo(aEmail);
    String wrongReset = resetCode.equals("000000") ? "111111" : "000000";
    String hashBefore = jdbc.queryForObject("SELECT password_hash FROM customer WHERE id = ?", String.class, a);
    err("POST /api/portal/auth/reset-password", null,
        postJson("/api/portal/auth/reset-password", Map.of("email", aEmail, "code", wrongReset, "password", "Portal-pass-10")))
        .andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT password_hash FROM customer WHERE id = ?", String.class, a)).as("错码：密码没改").isEqualTo(hashBefore);
    call("POST /api/portal/auth/reset-password", a,
        postJson("/api/portal/auth/reset-password", Map.of("email", aEmail, "code", resetCode, "password", "Portal-pass-10"))).andExpect(status().isOk());

    // 退出（无会话一次、有会话一次）
    err("POST /api/portal/auth/logout", null, postJson("/api/portal/auth/logout", Map.of()));
    call("POST /api/portal/auth/logout", b, postJson("/api/portal/auth/logout", Map.of(), sessionB)).andExpect(status().isOk());
    assertThat(sessionA2).isNotNull();

    // ---- 路由表里的门户接口都调过、每个都有一次出错调用
    Set<String> portal = portalEndpoints();
    Set<String> called = new TreeSet<>();
    Set<String> failedOnce = new TreeSet<>();
    for (Call c : calls) {
      called.add(c.endpoint());
      if (c.errorCase()) failedOnce.add(c.endpoint());
    }
    assertThat(called).as("门户接口要全部调到（新接口请加进这条测试）").containsAll(portal);
    assertThat(failedOnce).as("每个门户接口至少一次出错调用").containsAll(portal);

    // ---- 扫
    Map<Long, String> nos = new LinkedHashMap<>();
    for (long id : List.of(ib, a, b)) nos.put(id, noOf(id));
    assertThat(nos.values()).as("B0 起新注册的都是新格式").allSatisfy(n -> assertThat(CustomerNo.isNew(n)).as(n).isTrue());
    Set<String> found = new LinkedHashSet<>();
    for (Call c : calls) {
      String body = c.res().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
      if (!body.isBlank() && body.startsWith("{")) scanJson(c.endpoint(), JSON.readTree(body), c.self(), nos, found);
      for (String h : c.res().getHeaderNames()) {
        if (h.equalsIgnoreCase("Location") || h.equalsIgnoreCase("Set-Cookie") || h.equalsIgnoreCase("X-Trace-Id")
            || h.toLowerCase(Locale.ROOT).startsWith("x-crm-")) {
          for (String v : c.res().getHeaders(h)) scanText("HEADER " + c.endpoint() + " " + h, v, c.self(), nos, found);
        }
      }
    }
    Map<String, Long> people = Map.of(ibEmail, ib, aEmail, a, bEmail, b);
    for (var e : people.entrySet()) {
      String who = e.getValue() == ib ? "IB" : e.getValue() == a ? "A" : "B";
      for (var m : mailsTo(e.getKey())) scanText("mail→" + who, decoded(m), e.getValue(), nos, found);
      for (var n : jdbc.queryForList("SELECT title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id = ?", e.getValue())) {
        for (Object v : n.values()) scanText("notice→" + who, String.valueOf(v), e.getValue(), nos, found);
      }
    }
    Set<String> unexpected = new TreeSet<>(found);
    unexpected.removeAll(PENDING.keySet());
    assertThat(unexpected).as("对外出现了可推算的编号 / 内部 id / 别人的客户号").isEmpty();
    assertThat(found).as("PENDING 里的已经修好了：把那一行删掉").containsAll(PENDING.keySet());
  }

  void scanJson(String endpoint, JsonNode n, Long self, Map<Long, String> nos, Set<String> found) {
    if (n.isObject()) {
      for (var e : n.properties()) {
        String k = e.getKey();
        if (k.equals("traceId")) {
          // 追踪号是每个请求随机的 UUID（TraceIdFilter），不是内部 id；只要它还是随机的 32 位十六进制就放过
          // （MockMvc 不挂过滤器时是 null）
          if (!e.getValue().isNull() && !e.getValue().asString().matches("[0-9a-f]{32}")) found.add("KEY " + endpoint + " traceId 不是随机 UUID");
        } else if (k.equals("id") || k.endsWith("Id")) {
          found.add("KEY " + endpoint + " " + k);
        }
        scanJson(endpoint, e.getValue(), self, nos, found);
      }
    } else if (n.isArray()) {
      for (JsonNode x : n) scanJson(endpoint, x, self, nos, found);
    } else if (n.isString()) {
      scanText(endpoint, n.asString(), self, nos, found);
    }
  }

  static void scanText(String where, String text, Long self, Map<Long, String> nos, Set<String> found) {
    if (text == null) return;
    if (SEQUENTIAL.matcher(text).find()) found.add("SEQUENTIAL " + where);
    for (var e : nos.entrySet()) {
      if (e.getKey().equals(self)) continue;
      String no = e.getValue();
      if (text.contains(no) || text.contains(CustomerNo.display(no))) found.add("OTHER_NO " + where);
    }
  }

  /** 路由表里的 /api/portal/** 接口（方法 + 路径） */
  Set<String> portalEndpoints() {
    Set<String> out = new TreeSet<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
      for (String path : e.getKey().getPatternValues()) {
        if (!path.startsWith("/api/portal")) continue;
        for (var m : e.getKey().getMethodsCondition().getMethods()) out.add(m.name() + " " + path);
      }
    }
    assertThat(out).as("路由表里找得到门户接口").isNotEmpty();
    return out;
  }

  @Test
  @DisplayName("C162 B0 客户号不是身份凭证：门户接口没有一个以客户号作入参（参数名、@RequestParam、请求体记录的字段）")
  void 客户号不当凭证() {
    List<String> bad = new ArrayList<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods().entrySet()) {
      if (e.getKey().getPatternValues().stream().noneMatch(p -> p.startsWith("/api/portal"))) continue;
      for (MethodParameter p : e.getValue().getMethodParameters()) {
        p.initParameterNameDiscovery(new org.springframework.core.DefaultParameterNameDiscoverer());
        List<String> names = new ArrayList<>();
        names.add(p.getParameterName());
        RequestParam rp = p.getParameterAnnotation(RequestParam.class);
        if (rp != null) names.add(rp.value());
        if (p.hasParameterAnnotation(RequestBody.class) && p.getParameterType().isRecord()) {
          for (RecordComponent rc : p.getParameterType().getRecordComponents()) names.add(rc.getName());
        }
        for (String n : names) {
          if (n != null && (n.toLowerCase(Locale.ROOT).contains("customerno") || n.toLowerCase(Locale.ROOT).contains("customer_no"))) {
            bad.add(e.getValue().getShortLogMessage() + " " + n);
          }
        }
      }
    }
    assertThat(bad).isEmpty();
  }
}
