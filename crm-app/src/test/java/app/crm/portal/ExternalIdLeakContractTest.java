package app.crm.portal;

import app.crm.kyc.internal.KycTestHooks;
import app.crm.kyc.api.Kyc;
import app.crm.kyc.KycSamples;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.notify.api.TemplateKey;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.MethodParameter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 编号泄露契约测试（C162；PR-③ 方案 6.3.3；B0 建骨架，B1、B2 扩）。
 *
 * <p>造三个客户（IB、走 IB 推广链接注册的 A、自然注册的 B），把门户的<b>每一个</b>接口都调一遍（每个至少一次正常、一次出错），
 * 再扫全部响应正文（按文本整段扫；能按 JSON 解析的再扫键名，顶层是数组也扫）、<b>所有</b>响应头（名字和值）、发给这三人的邮件和站内信。
 * 出现下面任何一种就红（扫描逻辑在 {@link LeakScan}，审查的绕过写法逐条写成了反例，见 LeakScanTest）：
 * <ol>
 *   <li>JSON 键名、响应头名像内部 id：不分大小写以 id / ids 结尾（{@code customerId}、{@code ownerSalesID}、{@code customer_id}）；
 *       {@code traceId} 键和 {@code X-Trace-Id} 头例外，但值必须是随机 32 位十六进制；</li>
 *   <li>"类型-日期-序号"格式的编号（旧客户号 {@code KH-261209-000001}、所有 DocNo 单号），不分大小写、分隔符可以是连字符 / 空白 / 不写——看两个就能推出量；</li>
 *   <li>不是本人的客户号：比对前把文本规范化（全角折半角、转大写、去掉一切非字母数字），小写、连字符或空格分段的写法都认。</li>
 * </ol>
 * 门户接口清单从 Spring 的路由表里取：新加的 {@code /api/portal/**} 接口没写进这里的调用就红；<b>没写 HTTP 方法的门户接口直接红</b>
 * （什么方法都接，清单查不全；PR #31 审查 🟡1）；<b>门户路径上不许有函数式路由</b>（{@code RouterFunction} 不在注解路由表里，B1 核对 🟡1，{@link #门户没有函数式路由}）。
 *
 * <p><b>已知还没修的</b>（{@link #PENDING}）：方案里排在 B2 修（B1 的 4 行已修好删掉）。规则是<b>只许删、不许加</b>（项目地图约定第 38 条；要加须按底线 6 报 Amos）：
 * <ul>
 *   <li>它们必须仍然出现，修掉以后这里也会红，逼着把那一行删掉；</li>
 *   <li>PENDING 的键和 {@link #BASELINE} <b>完全一样</b>（B1 核对 🟡3：修好的从两边一起删，删掉的不能再从 PENDING 加回来）；BASELINE 写死在这里，
 *       只能变少——{@code scripts/check-leak-baseline.mjs} 拿它和 staging 上的比，多一行、或两者不一致就红（CI basic）。</li>
 * </ul>
 * 不是放宽：B0 之前没有这条测试。
 *
 * <p>"客户号不当凭证"那条（{@link #客户号不当凭证}）是<b>启发式检查</b>（PR #31 审查 🟡6），只看名字。查不到的写法：
 * 参数或字段叫 {@code no}、{@code number}、{@code code}、{@code ref} 之类不带 customerNo 的名字；用 {@code Map}、{@code JsonNode}、{@code String}
 * 接整个请求体再自己取；用普通类（不是 record）或嵌套 record 接请求体；从请求头、Cookie、路径片段里取（{@code @PathVariable} 只在名字带 customerNo 时认得出）。
 * 这些靠审查。
 */
class ExternalIdLeakContractTest extends PortalTestSupport {
  @Autowired
  app.crm.kyc.internal.KycService kycService;
  @Autowired
  app.crm.funds.api.WalletOps walletOps;
  @Autowired
  org.springframework.transaction.PlatformTransactionManager txm;
  @Autowired
  app.crm.common.dispatch.AfterCommitDispatcher dispatcher;

  /**
   * 基线：B0 合并时已知没修的全部问题。<b>只许删行、不许加行、不许改字</b>（check-leak-baseline 拿它和 staging 上的比；
   * 只许写字符串字面量）。由谁删见 PENDING 和项目索引待办。
   */
  static final Set<String> BASELINE = Set.of();

  /** 方案已排期的已知问题：键 → 在哪个 PR 修。键和 BASELINE 完全一样（只许两边一起删） */
  static final Map<String, String> PENDING = Map.of();

  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mappings;

  /** 记下来的响应：调用名（方法 + 路径）、属于谁（本人客户 id，没有就 null）、是不是出错的那次调用、响应 */
  record Call(String endpoint, Long self, boolean errorCase, MockHttpServletResponse res) {}

  final List<Call> calls = new ArrayList<>();

  /** 这条测试自己发过的请求编号（请求正文里的 requestId）：扫描时回应里 requestId 等于其中之一才不算"内部 id"（#165 复审方案 A） */
  final Set<String> sentRequestIds = new TreeSet<>();

  /** 回应里的错误码（JSON 的 code 字段）；没有或读不出就是"-" */
  static String errorCode(MockHttpServletResponse res) {
    try {
      var n = tools.jackson.databind.json.JsonMapper.builder().build().readTree(res.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
      return n != null && n.hasNonNull("code") ? n.get("code").asString() : "-";
    } catch (Exception e) {
      return "-";
    }
  }

  @Override
  protected org.springframework.test.web.servlet.ResultActions postJson(String url, Map<String, ?> body, jakarta.servlet.http.Cookie... cookies) throws Exception {
    Object rid = body == null ? null : body.get("requestId");
    if (rid instanceof String r) sentRequestIds.add(r);
    return super.postJson(url, body, cookies);
  }

  /** 正常调用里允许不是 2xx 的（测试里没配 MT5 网关 / TopUP）："接口 状态码 错误码"，每个出现几次就写几次；错误码也要对上（换成别的错就红） */
  static final List<String> NO_EXTERNAL = List.of("GET /api/portal/transfers/max 503 GATEWAY_URL_MISSING", "POST /api/portal/transfers/wallet-to-mt5 409 MT5_PAUSED",
      "POST /api/portal/transfers/mt5-to-wallet 409 MT5_PAUSED", "POST /api/portal/transfers/account-to-account 409 MT5_PAUSED");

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

  /** 某个 MT5 账号"改 MT5 主密码 / 只读密码"的审计条数（result 不为空时只数这个结果的） */
  /** 这个客户的划转单（钱包 → MT5、MT5 → 钱包）张数：被拒的划转请求不该建单（B3-5 登记） */
  long transfersOf(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type IN ('WALLET_TO_MT5', 'MT5_TO_WALLET')", Long.class, customerId);
  }

  /** 这个客户的互转单（父单 + 子单）张数：被拒的互转请求不该建单（B3-6 登记） */
  long accountTransfersOf(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type IN ('TRANSFER_PARENT', 'TRANSFER_CHILD')", Long.class, customerId);
  }

  /** 这个客户的出金单张数：被拒的出金请求不该建单（B4-1 派工前登记） */
  long withdrawFundTxOf(long customerId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'WITHDRAW'", Long.class, customerId);
  }

  /** 这个客户主钱包的冻结：被拒的出金请求不该冻结（B4-1 派工前登记） */
  java.math.BigDecimal frozenOf(long customerId) {
    return jdbc.queryForObject("SELECT frozen FROM wallet WHERE customer_id = ? AND kind = 'MAIN'", java.math.BigDecimal.class, customerId);
  }

  /**
   * crm-flaky-audit#1 / #2：撤回改杠杆单相关的审计——操作人是这个客户的任何一条，或对象是这两个账号、它们的改杠杆单、对应审批单的任何一条。
   * 只用在"撤回成功后计数看得见"的反向核对；"被拒不记审计"数整张表（这个窄计数看不见系统名下、对象不在名单里的，#321 审查 🔴1）。
   */
  long leverageWithdrawAudits(long customerId, long... logins) {
    String in = String.join(",", java.util.Collections.nCopies(logins.length, "?"));
    List<Object> args = new java.util.ArrayList<>();
    args.add(customerId);
    for (int k = 0; k < 4; k++) for (long l : logins) args.add(l);
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE (actor_type = 'CUSTOMER' AND actor_id = ?)"
        + " OR (object_type = 'mt_account' AND object_id IN (SELECT CAST(a.login AS CHAR) FROM mt_account a WHERE a.login IN (" + in + ")))"
        + " OR (object_type = 'mt_leverage_order' AND object_id IN (SELECT CAST(o.id AS CHAR) FROM mt_leverage_order o WHERE o.login IN (" + in + ")))"
        + " OR (object_type = 'mt_leverage_order' AND object_id IN (SELECT o.order_no FROM mt_leverage_order o WHERE o.login IN (" + in + ")))"
        + " OR (object_type = 'approval' AND object_id IN (SELECT CAST(p.id AS CHAR) FROM approval p WHERE p.type = 'MT_LEV'"
        + " AND p.ref_id IN (SELECT o.order_no FROM mt_leverage_order o WHERE o.login IN (" + in + "))))", Long.class, args.toArray());
  }

  long mtPasswordAudits(long login, String result) {
    String sql = "SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_account' AND object_id = ? AND action IN ('改 MT5 主密码', '改 MT5 只读密码')";
    if (result == null) return jdbc.queryForObject(sql, Long.class, String.valueOf(login));
    return jdbc.queryForObject(sql + " AND JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.result')) = ?", Long.class, String.valueOf(login), result);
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

    // B1：推荐人（有效 Cookie 回打码名，失效的回空）、注册页常量（Accept 不对 406 当出错那次）
    call("GET /api/portal/auth/referrer", null, getAs("/api/portal/auth/referrer", promoCookie)).andExpect(status().isOk())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.promoCode").value(promo));
    err("GET /api/portal/auth/referrer", null, getAs("/api/portal/auth/referrer", new Cookie("crm_promo", "0".repeat(64)))).andExpect(status().isOk())
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.referrer").isEmpty());
    call("GET /api/portal/auth/config", null, getAs("/api/portal/auth/config")).andExpect(status().isOk());
    err("GET /api/portal/auth/config", null, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/portal/auth/config")
        .accept(org.springframework.http.MediaType.IMAGE_PNG))).andExpect(status().isNotAcceptable());

    // A：走推广链接注册（先一次错码，再成功）
    String aEmail = uniqueEmail("leak-a");
    err("POST /api/portal/auth/code", null, postJson("/api/portal/auth/code", Map.of("email", "not-an-email", "purpose", "register")))
        .andExpect(status().isBadRequest());
    assertThat(mailsTo("not-an-email")).as("邮箱不对：没发信").isEmpty();
    err("POST /api/portal/auth/code", null, postJson("/api/portal/auth/code", Map.of("email", aEmail, "purpose", "register", "country", "KP")))
        .andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer_email_code WHERE email_lc = ?", Integer.class, aEmail.toLowerCase(Locale.ROOT)))
        .as("不接受的国家：没建验证码记录").isZero();
    call("POST /api/portal/auth/code", null, postJson("/api/portal/auth/code", Map.of("email", aEmail, "purpose", "register", "country", "TH")))
        .andExpect(status().isOk());
    String aCode = codeSentTo(aEmail);
    String wrong = aCode.equals("000000") ? "111111" : "000000";
    err("POST /api/portal/auth/register", null, postJson("/api/portal/auth/register", reg(aEmail, wrong), promoCookie)).andExpect(status().isBadRequest());
    Map<String, Object> badVia = reg(aEmail, aCode);
    badVia.put("promoVia", "ib");
    err("POST /api/portal/auth/register", null, postJson("/api/portal/auth/register", badVia, promoCookie)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM customer WHERE email_lc = ?", Integer.class, aEmail.toLowerCase(Locale.ROOT))).as("promoVia 不对：没建客户")
        .isZero();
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
    call("POST /api/portal/auth/lang", a, postJson("/api/portal/auth/lang", Map.of("lang", "en"), sessionA)).andExpect(status().isOk());
    err("POST /api/portal/auth/lang", a, postJson("/api/portal/auth/lang", Map.of("lang", "fr"), sessionA)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT portal_lang FROM customer WHERE id = ?", String.class, a)).as("语言不对：没改").isEqualTo("en");
    err("POST /api/portal/auth/lang", null, postJson("/api/portal/auth/lang", Map.of("lang", "zh"))).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT portal_lang FROM customer WHERE id = ?", String.class, a)).as("没登录：没改").isEqualTo("en");
    call("GET /api/portal/auth/me", a, getAs("/api/portal/auth/me", sessionA)).andExpect(status().isOk());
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
    params.put("fullName", KycSamples.NAME);
    params.put("address", KycSamples.ADDRESS);
    params.put("phone", KycSamples.PHONE);
    params.put("terms", Kyc.AGREEMENTS.get("TERMS"));
    params.put("risk", Kyc.AGREEMENTS.get("RISK"));
    Map<String, MockMultipartFile> uploads = Map.of(
        "front", new MockMultipartFile("front", "front.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3}),
        "back", new MockMultipartFile("back", "back.jpg", "image/jpeg", new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 4, 5, 6}),
        "selfie", new MockMultipartFile("selfie", "selfie.jpg", "image/jpeg", KycSamples.jpeg(16)),
        "addressProof", new MockMultipartFile("addressProof", "addr.jpg", "image/jpeg", KycSamples.jpeg(24)));
    Map<String, String> bad = new HashMap<>(params);
    bad.put("birthDate", "2020-01-01");
    err("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", bad, uploads, sessionA)).andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Integer.class, a)).as("未满 18：没建 KYC 单").isZero();
    call("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", params, uploads, sessionA)).andExpect(status().isOk());
    call("GET /api/portal/kyc", a, getAs("/api/portal/kyc", sessionA)).andExpect(status().isOk());
    // B2：驳回（站内信、邮件带后端生成的中英总原因）→ 门户看驳回项 → 补件（传了没被驳回的项 400、只传被驳回的 200）→ 再看
    long appA = jdbc.queryForObject("SELECT id FROM kyc_application WHERE customer_id = ? ORDER BY id DESC LIMIT 1", Long.class, a);
    KycTestHooks.reject(kycService, appA, List.of(new Kyc.RejectItem("SELFIE", "OTHER", "请露出整张脸")));
    call("GET /api/portal/kyc", a, getAs("/api/portal/kyc", sessionA)).andExpect(status().isOk()).andExpect(jsonPath("$.openItems[0]").value("SELFIE"));
    long apps = jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, a);
    err("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", Map.of(), Map.of("front", uploads.get("front"), "selfie", uploads.get("selfie")), sessionA))
        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("KYC_ITEM_NOT_REJECTED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kyc_application WHERE customer_id = ?", Long.class, a)).as("补件被拒：没建新版本").isEqualTo(apps);
    call("POST /api/portal/kyc", a, postMultipart("/api/portal/kyc", Map.of(), Map.of("selfie", uploads.get("selfie")), sessionA)).andExpect(status().isOk());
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

    // ---- B2-3 交易账号（含账号类型）、B2-4 改杠杆（外包门户接口，我方补登记；第 2 轮推广页接口已删）：用已认证的 IB 登录
    Cookie sessionIb = postJson("/api/portal/auth/login", Map.of("email", ibEmail, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    assertThat(sessionIb).as("IB 登录拿到会话").isNotNull();
    call("GET /api/portal/accounts/types", ib, getAs("/api/portal/accounts/types", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/accounts/types", null, getAs("/api/portal/accounts/types")).andExpect(status().isUnauthorized());
    call("GET /api/portal/accounts", ib, getAs("/api/portal/accounts", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/accounts", null, getAs("/api/portal/accounts")).andExpect(status().isUnauthorized());
    err("POST /api/portal/accounts", ib, postJson("/api/portal/accounts", Map.of("type", "NO_SUCH_TYPE", "leverage", 100), sessionIb)).andExpect(status().is4xxClientError());
    err("POST /api/portal/accounts", ib, postJson("/api/portal/accounts", Map.of("type", "STANDARD", "leverage", 100), sessionIb))
        .andExpect(status().isConflict()); // 还没过 KYC
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id = ?", Long.class, ib)).as("开户被拒：没建开户单").isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '开户' AND actor_type = 'CUSTOMER' AND actor_id = ?", Long.class, ib)).as("开户被拒：没记审计").isZero();
    // B3-1 入金地址（外包门户接口，我方补登记）：没登录 401、链不对 400、还没认证 409 KYC_REQUIRED
    err("GET /api/portal/deposit/address", null, getAs("/api/portal/deposit/address?chain=TRC20")).andExpect(status().isUnauthorized());
    err("GET /api/portal/deposit/address", ib, getAs("/api/portal/deposit/address?chain=XRP", sessionIb)).andExpect(status().isBadRequest());
    err("GET /api/portal/deposit/address", ib, getAs("/api/portal/deposit/address?chain=TRC20", sessionIb)).andExpect(status().isConflict());
    customers.setStatus(ib, Customers.ACTIVE, "STAFF", 1L, LocalDateTime.parse("2026-01-02T00:00:00"));
    // 认证后：TRC20 先放一个已有地址（测试里没配 TopUP，不去取），正常回应照样扫；ERC20 没有地址、要去 TopUP 取 → 502，出错回应也扫
    String depAddr = "T" + java.util.stream.IntStream.range(0, 33)
        .mapToObj(i -> String.valueOf("ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".charAt(java.util.concurrent.ThreadLocalRandom.current().nextInt(49))))
        .collect(java.util.stream.Collectors.joining());
    jdbc.update("INSERT INTO deposit_address (customer_id, chain, address, provider, created_at) VALUES (?, 'TRC20', ?, 'TOPUP', UTC_TIMESTAMP(3))", ib, depAddr);
    call("GET /api/portal/deposit/address", ib, getAs("/api/portal/deposit/address?chain=TRC20", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.address").value(depAddr));
    err("GET /api/portal/deposit/address", ib, getAs("/api/portal/deposit/address?chain=ERC20", sessionIb)).andExpect(status().is5xxServerError());
    // crm-proto-gap-2 新 14：入金页"等待确认"提示的依据（在途笔数），没登录 401
    call("GET /api/portal/deposit/in-transit", ib, getAs("/api/portal/deposit/in-transit", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.count").value(0));
    err("GET /api/portal/deposit/in-transit", null, getAs("/api/portal/deposit/in-transit")).andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM deposit_address WHERE customer_id = ? AND chain = 'ERC20'", Long.class, ib)).as("TopUP 取不到：不落库").isZero();
    // 测试里没配网关地址 = MT5 连接断开：开户暂停中、不建单（R-03-03、AC-03-06，第 2 批开户缺口起；以前是建单后按"确定没发出"退回），照样扫回应
    err("POST /api/portal/accounts", ib, postJson("/api/portal/accounts", Map.of("type", "STANDARD", "leverage", 100), sessionIb))
        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("MT_OPEN_PAUSED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_open_order WHERE customer_id = ?", Long.class, ib)).as("网关断开：没建开户单").isZero();
    call("GET /api/portal/accounts", ib, getAs("/api/portal/accounts", sessionIb)).andExpect(status().isOk());
    // 号池是全库共用的（LoginPoolDbTest 假定全是空闲）：把这次开户占掉的号还回去
    jdbc.update("UPDATE mt_login_pool SET status = 'FREE', reserved_at = NULL, sent_at = NULL, used_at = NULL, void_reason = NULL, opened_order_id = NULL"
        + " WHERE login IN (SELECT login FROM mt_open_order WHERE customer_id = ? AND login IS NOT NULL)", ib);

    // 改杠杆两条路都走一遍：档位内直接发（STANDARD 的 200），档位外进审批（300）。两个账号，免得第一张单没结束挡住第二张
    // 种子客户没填姓名：审批发起人按客户号兜底（第 3 轮 🔴I），不再给 IB 补姓名
    assertThat(jdbc.queryForObject("SELECT name FROM customer WHERE id = ?", String.class, ib)).as("IB 没填姓名").isNull();
    long mtLogin = 9_000_000L + Math.floorMod(System.nanoTime(), 900_000L);
    long mtLogin2 = mtLogin + 1;
    for (long l : List.of(mtLogin, mtLogin2)) {
      jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, account_type_code, leverage, balance, credit, status, synced_at)"
          + " VALUES (?, ?, ?, 'STANDARD', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3))", l, ib, "real\\standard");
    }
    err("POST /api/portal/leverage", ib, postJson("/api/portal/leverage", Map.of("login", mtLogin, "leverage", 100, "reason", "杠杆没变"), sessionIb))
        .andExpect(status().isBadRequest());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE login = ?", Long.class, mtLogin)).as("改杠杆被拒：没建单").isZero();
    call("POST /api/portal/leverage", ib, postJson("/api/portal/leverage", Map.of("login", mtLogin, "leverage", 200, "reason", "编号契约"), sessionIb))
        .andExpect(status().isOk());
    call("POST /api/portal/leverage", ib, postJson("/api/portal/leverage", Map.of("login", mtLogin2, "leverage", 300, "reason", "编号契约·审批"), sessionIb))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval WHERE type = 'MT_LEV' AND ref_id IN (SELECT order_no FROM mt_leverage_order WHERE login = ?)",
        Long.class, mtLogin2)).as("档位外的进了审批").isEqualTo(1L);
    call("GET /api/portal/leverage", ib, getAs("/api/portal/leverage", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/leverage", null, getAs("/api/portal/leverage")).andExpect(status().isUnauthorized());
    // AC-15-53 撤回：没有待审单的账号 404；档外那张待审、没人领取 → 撤回成功（回应里没有单号、审批单号）
    // crm-flaky-audit#1 / #2：档位内那张（mtLogin → 200）提交后交给发送线程发 MT5，测试里没网关 → 发送线程随后写"改杠杆结果"审计。
    // 以前不等就数整张 audit_log，这条迟到的审计落在"撤回前后"之间就红（CI aaa17fbf：105213 → 105214）。
    // 两次计数前都先等发送线程做完（全局唯一的发送线程池，前面用例 / 类交的也一起等完；定时任务测试里推迟 1 小时），"被拒不记审计"照旧数整张表：
    // 被拒的撤回写了任何一条审计（不管记在谁名下、对象是什么）都会红（#321 审查 🔴1：只数相关对象会漏掉系统名下、对象不在名单里的）
    app.crm.testsupport.DispatchIdle.await(dispatcher);
    long auditsBeforeWithdraw = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class);
    long leverageAuditsBefore = leverageWithdrawAudits(ib, mtLogin, mtLogin2);
    err("POST /api/portal/leverage/{login}/withdraw", ib, postJson("/api/portal/leverage/" + mtLogin + "/withdraw", Map.of(), sessionIb))
        .andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM mt_leverage_order WHERE status = 'WITHDRAWN' AND login IN (?, ?)", Long.class, mtLogin, mtLogin2))
        .as("被拒的撤回没有撤掉任何单").isZero();
    app.crm.testsupport.DispatchIdle.await(dispatcher);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log", Long.class)).as("被拒的撤回不记审计").isEqualTo(auditsBeforeWithdraw);
    call("POST /api/portal/leverage/{login}/withdraw", ib, postJson("/api/portal/leverage/" + mtLogin2 + "/withdraw", Map.of(), sessionIb))
        .andExpect(status().isOk());
    assertThat(jdbc.queryForObject("SELECT status FROM mt_leverage_order WHERE login = ?", String.class, mtLogin2)).isEqualTo("WITHDRAWN");
    // 反过来核这个计数看得见撤回写的审计（不然"不变"永远成立）：撤回成功 → 多了这个客户名下的"撤回"
    assertThat(leverageWithdrawAudits(ib, mtLogin, mtLogin2)).as("撤回成功记了审计，计数看得见").isGreaterThan(leverageAuditsBefore);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'CUSTOMER' AND actor_id = ? AND object_type = 'approval' AND action = '撤回'",
        Long.class, ib)).as("撤回审计记在客户名下").isEqualTo(1L);
    // 有账号快照后再查一次账号列表（账号行要出现，且只带类型代码 / 名称，不带 MT5 组名）
    call("GET /api/portal/accounts", ib, getAs("/api/portal/accounts", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.accounts[?(@.login == " + mtLogin + ")].type").value("STANDARD"));

    // CU-08 改 MT5 密码：别人的 / 不存在的登录号 404，类型不对、密码太弱 400；本人账号在测试里没网关 → 502，照样扫回应
    // 被拒的 4 次都在调网关之前：不记审计（只有真去改了才记，成功失败都记）
    String pw = "/api/portal/accounts/%d/password";
    long pwBefore = mtPasswordAudits(mtLogin, null);
    long otherBefore = mtPasswordAudits(1L, null);
    err("POST /api/portal/accounts/{login}/password", ib, postJson(pw.formatted(1L), Map.of("type", "main", "password", "Abcdef12"), sessionIb))
        .andExpect(status().isNotFound());
    assertThat(mtPasswordAudits(1L, null)).as("别人的 / 不存在的账号：不记审计").isEqualTo(otherBefore);
    err("POST /api/portal/accounts/{login}/password", ib, postJson(pw.formatted(mtLogin), Map.of("type", "trade", "password", "Abcdef12"), sessionIb))
        .andExpect(status().isBadRequest());
    assertThat(mtPasswordAudits(mtLogin, null)).as("类型不对：不记审计").isEqualTo(pwBefore);
    err("POST /api/portal/accounts/{login}/password", ib, postJson(pw.formatted(mtLogin), Map.of("type", "main", "password", "short"), sessionIb))
        .andExpect(status().isBadRequest());
    assertThat(mtPasswordAudits(mtLogin, null)).as("密码太弱：不记审计").isEqualTo(pwBefore);
    err("POST /api/portal/accounts/{login}/password", null, postJson(pw.formatted(mtLogin), Map.of("type", "main", "password", "Abcdef12")))
        .andExpect(status().isUnauthorized());
    assertThat(mtPasswordAudits(mtLogin, null)).as("没登录：不记审计").isEqualTo(pwBefore);
    long failedBefore = mtPasswordAudits(mtLogin, "FAILED");
    err("POST /api/portal/accounts/{login}/password", ib, postJson(pw.formatted(mtLogin), Map.of("type", "investor", "password", "Abcdef12"), sessionIb))
        .andExpect(status().is5xxServerError());
    assertThat(mtPasswordAudits(mtLogin, "FAILED")).as("真去改了（这里没配网关、没改成）：记一条结果 FAILED 的审计").isEqualTo(failedBefore + 1);

    // B3-5 钱包 ↔ MT5 划转（第 3 批派工前我方登记，路径照 B3-5 开工说明）：外包实现前这些路由还不存在、回 4xx，照样扫；
    // 实现后这里扫真回应——划转记录、站内信里出现"类型-日期-序号"的单号（W2M-261217-…）就红（C162，说明书 06 的 6.5"客户看单号"与此冲突，派工前已报主会话、待 Amos 定）。
    // 先放一张本人已完成的钱包 → MT5 单，让记录列表有东西可扫
    String w2mNo = "W2M-261217-" + (100_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(900_000));
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, mt5_deal, server_day, created_at, updated_at)"
        + " VALUES (?, 'WALLET_TO_MT5', 'DONE', ?, ?, 100.00, 'MAIN', '9001', '2026-12-17', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", w2mNo, ib, mtLogin);
    long transfersBefore = transfersOf(ib);
    call("GET /api/portal/transfers", ib, getAs("/api/portal/transfers", sessionIb));
    err("GET /api/portal/transfers", null, getAs("/api/portal/transfers")).andExpect(status().is4xxClientError());
    call("GET /api/portal/transfers/max", ib, getAs("/api/portal/transfers/max?login=" + mtLogin, sessionIb));
    err("GET /api/portal/transfers/max", ib, getAs("/api/portal/transfers/max?login=1", sessionIb)).andExpect(status().is4xxClientError());
    err("POST /api/portal/transfers/wallet-to-mt5", null, postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", String.valueOf(mtLogin), "amount", "1.00", "requestId", "leak-anon-wallet-to-mt5")))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("钱包 → MT5 没登录：没建单").isEqualTo(transfersBefore);
    err("POST /api/portal/transfers/wallet-to-mt5", ib, postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", "1", "amount", "1.00", "requestId", "leak-other-wallet-to-mt5"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("钱包 → MT5 别人的 / 不存在的账号：没建单").isEqualTo(transfersBefore);
    err("POST /api/portal/transfers/wallet-to-mt5", ib, postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", String.valueOf(mtLogin), "amount", "0.001", "requestId", "leak-amt-wallet-to-mt5"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("钱包 → MT5 金额超过两位小数：没建单").isEqualTo(transfersBefore);
    // 本人账号、金额合法：测试里没配网关（= MT5 断开），回什么由实现定（暂停中 / 处理中），回应照样扫
    call("POST /api/portal/transfers/wallet-to-mt5", ib, postJson("/api/portal/transfers/wallet-to-mt5", Map.of("login", String.valueOf(mtLogin), "amount", "1.00", "requestId", "leak-ok-wallet-to-mt5"), sessionIb));
    err("POST /api/portal/transfers/mt5-to-wallet", null, postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", String.valueOf(mtLogin), "amount", "1.00", "requestId", "leak-anon-mt5-to-wallet")))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("MT5 → 钱包 没登录：没建单").isEqualTo(transfersBefore);
    err("POST /api/portal/transfers/mt5-to-wallet", ib, postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", "1", "amount", "1.00", "requestId", "leak-other-mt5-to-wallet"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("MT5 → 钱包 别人的 / 不存在的账号：没建单").isEqualTo(transfersBefore);
    err("POST /api/portal/transfers/mt5-to-wallet", ib, postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", String.valueOf(mtLogin), "amount", "0.001", "requestId", "leak-amt-mt5-to-wallet"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(transfersOf(ib)).as("MT5 → 钱包 金额超过两位小数：没建单").isEqualTo(transfersBefore);
    // 本人账号、金额合法：测试里没配网关（= MT5 断开），回什么由实现定（暂停中 / 处理中），回应照样扫
    call("POST /api/portal/transfers/mt5-to-wallet", ib, postJson("/api/portal/transfers/mt5-to-wallet", Map.of("login", String.valueOf(mtLogin), "amount", "1.00", "requestId", "leak-ok-mt5-to-wallet"), sessionIb));

    // B3-6 账号互转（第 3 批派工前我方登记，路径和请求体照 B3-6 开工说明）：外包实现前路由不存在、回 4xx，照样扫；被拒不建单。
    // 先放一张本人已完成的互转（父单 + 两张子单），让划转记录里有互转那一行可扫（单号 TRF-… 出现在回应、站内信里就红）
    int trfSeq = 100_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(800_000);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, server_day, created_at, updated_at)"
        + " VALUES (?, 'TRANSFER_PARENT', 'DONE', ?, ?, 100.00, 'MAIN', '2026-12-18', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", "TRF-261218-" + trfSeq, ib, mtLogin);
    long trfParent = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, "TRF-261218-" + trfSeq);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, parent_tx_id, mt5_deal, sent_at_utc, server_day, created_at, updated_at)"
        + " VALUES (?, 'TRANSFER_CHILD', 'DONE', ?, ?, 100.00, 'MAIN', ?, '9002', UTC_TIMESTAMP(3), '2026-12-18', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        "TRF-261218-" + (trfSeq + 1), ib, mtLogin, trfParent);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, wallet_kind, parent_tx_id, mt5_deal, sent_at_utc, server_day, created_at, updated_at)"
        + " VALUES (?, 'TRANSFER_CHILD', 'DONE', ?, ?, 100.00, 'MAIN', ?, '9003', UTC_TIMESTAMP(3), '2026-12-18', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        "TRF-261218-" + (trfSeq + 2), ib, mtLogin2, trfParent);
    // 别的客户（A）名下的一个账号：转入别人的账号要被拒
    long otherLogin = mtLogin + 2;
    jdbc.update("INSERT INTO mt_account (login, customer_id, group_name, account_type_code, leverage, balance, credit, status, synced_at)"
        + " VALUES (?, ?, ?, 'STANDARD', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3))", otherLogin, a, "real\\standard");
    long a2aBefore = accountTransfersOf(ib);
    call("GET /api/portal/transfers", ib, getAs("/api/portal/transfers", sessionIb));
    err("POST /api/portal/transfers/account-to-account", null, postJson("/api/portal/transfers/account-to-account",
        Map.of("fromLogin", String.valueOf(mtLogin), "toLogin", String.valueOf(mtLogin2), "amount", "1.00", "requestId", "leak-anon-a2a")))
        .andExpect(status().is4xxClientError());
    assertThat(accountTransfersOf(ib)).as("互转 没登录：没建单").isEqualTo(a2aBefore);
    err("POST /api/portal/transfers/account-to-account", ib, postJson("/api/portal/transfers/account-to-account",
        Map.of("fromLogin", String.valueOf(mtLogin), "toLogin", String.valueOf(otherLogin), "amount", "1.00", "requestId", "leak-other-a2a"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(accountTransfersOf(ib)).as("互转 转入别人的账号：没建单").isEqualTo(a2aBefore);
    assertThat(accountTransfersOf(a)).as("互转 转入别人的账号：对方也没有单").isZero();
    err("POST /api/portal/transfers/account-to-account", ib, postJson("/api/portal/transfers/account-to-account",
        Map.of("fromLogin", "1", "toLogin", String.valueOf(mtLogin2), "amount", "1.00", "requestId", "leak-missing-a2a"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(accountTransfersOf(ib)).as("互转 转出账号不存在：没建单").isEqualTo(a2aBefore);
    err("POST /api/portal/transfers/account-to-account", ib, postJson("/api/portal/transfers/account-to-account",
        Map.of("fromLogin", String.valueOf(mtLogin), "toLogin", String.valueOf(mtLogin2), "amount", "0.001", "requestId", "leak-amt-a2a"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(accountTransfersOf(ib)).as("互转 金额超过两位小数：没建单").isEqualTo(a2aBefore);
    // 本人两个账号、金额合法：测试里没配网关（= MT5 断开），回什么由实现定（暂停中 / 处理中），回应照样扫
    call("POST /api/portal/transfers/account-to-account", ib, postJson("/api/portal/transfers/account-to-account",
        Map.of("fromLogin", String.valueOf(mtLogin), "toLogin", String.valueOf(mtLogin2), "amount", "1.00", "requestId", "leak-ok-a2a"), sessionIb));

    // B4-1 出金（第 4 批派工前我方登记，路径、请求体照第 4 批任务书（三）B4-1"门户接口写死"）：外包实现前路由不存在、回 4xx，照样扫；被拒不建单、不冻结。
    // Q6 A（Amos 2026-12-18）：门户不显示出金单号，按请求编号认单——出金记录、详情、站内信、邮件里出现"类型-日期-序号"的单号（WDR-…）就红（C162）。
    // 钱包先放 100.00 可用（经 WalletOps 入账），验证码按"登录后"用途 withdraw 发到邮箱（发不出就用一个错的码，回应照样扫）
    // 出金这段给 IB 补上姓名：没姓名的客户提交出金，审计的 actor_name 是 null（audit_log 非空）→ 500（#165 复审 🟡1 补合法提交时发现，
    // 已报协调另排；改杠杆那段要的"没姓名按客户号兜底"在上面已经走过）
    jdbc.update("UPDATE customer SET name = ? WHERE id = ?", "编号契约 IB", ib);
    // 走 WalletOps 入账（带流水）：直接改库的余额没有流水，合法提交冻结时流水接不上会 500（#165 复审 🟡1 补合法提交时发现）
    new org.springframework.transaction.support.TransactionTemplate(txm).executeWithoutResult(st ->
        walletOps.credit(ib, app.crm.funds.api.Wallets.MAIN, new java.math.BigDecimal("100.00"), null));
    int mailsBefore = mailsTo(ibEmail).size();
    postJson("/api/portal/auth/code", Map.of("email", ibEmail, "purpose", "withdraw"), sessionIb);
    String wdrCode = mailsTo(ibEmail).size() > mailsBefore ? codeSentTo(ibEmail) : "000000";
    String wdrAddr = "TPL3gGZGY7JtWyEh512vRhYyYFTLPgWcxu";
    long wdrTxBefore = withdrawFundTxOf(ib);
    java.math.BigDecimal frozenBefore = frozenOf(ib);
    call("GET /api/portal/withdrawals", ib, getAs("/api/portal/withdrawals", sessionIb));
    err("GET /api/portal/withdrawals", null, getAs("/api/portal/withdrawals")).andExpect(status().is4xxClientError());
    call("GET /api/portal/withdrawals/quote", ib, getAs("/api/portal/withdrawals/quote?chain=TRC20", sessionIb));
    err("GET /api/portal/withdrawals/quote", null, getAs("/api/portal/withdrawals/quote?chain=TRC20")).andExpect(status().is4xxClientError());
    err("POST /api/portal/withdrawals", null, postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", wdrAddr, "amount", "10.00", "code", wdrCode, "requestId", "leak-anon-withdraw")))
        .andExpect(status().is4xxClientError());
    assertThat(withdrawFundTxOf(ib)).as("出金 没登录：没建单").isEqualTo(wdrTxBefore);
    err("POST /api/portal/withdrawals", ib, postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", "not-an-address", "amount", "10.00", "code", wdrCode, "requestId", "leak-addr-withdraw"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(withdrawFundTxOf(ib)).as("出金 地址格式不对：没建单").isEqualTo(wdrTxBefore);
    assertThat(frozenOf(ib)).as("出金 地址格式不对：没冻结").isEqualByComparingTo(frozenBefore);
    err("POST /api/portal/withdrawals", ib, postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", wdrAddr, "amount", "0.001", "code", wdrCode, "requestId", "leak-amt-withdraw"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(withdrawFundTxOf(ib)).as("出金 金额超过两位小数：没建单").isEqualTo(wdrTxBefore);
    assertThat(frozenOf(ib)).as("出金 金额超过两位小数：没冻结").isEqualByComparingTo(frozenBefore);
    err("POST /api/portal/withdrawals", ib, postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", wdrAddr, "amount", "100000.00", "code", wdrCode, "requestId", "leak-short-withdraw"), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(withdrawFundTxOf(ib)).as("出金 可用不足：没建单").isEqualTo(wdrTxBefore);
    assertThat(frozenOf(ib)).as("出金 可用不足：没冻结").isEqualByComparingTo(frozenBefore);
    // 本人、地址和金额合法：建单冻结、进审批（回什么由实现定），回应照样扫；再按请求编号查回、看列表、撤回
    // 合法提交要一个有效的出金验证码：前面发码已经撞上按 IP 限次（发不出时用的是错码 000000），这里直接放一条码进库（只在测试里；码不经过邮件也不影响扫回应），
    // 这样"本人撤回待审出金"真的走到（#165 复审 🟡1：以前这里提交就 400，撤回 404，状态码没人看）
    String wdrCodeOk = "246810";
    java.time.LocalDateTime codeNow = java.time.LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    jdbc.update("INSERT INTO customer_email_code (email_lc, purpose, code_hash, sent_at, expires_at, ip) VALUES (?,?,?,?,?,?)", ibEmail.toLowerCase(java.util.Locale.ROOT),
        "WITHDRAW", app.crm.common.crypto.DocCrypto.sha256(wdrCodeOk.getBytes(java.nio.charset.StandardCharsets.UTF_8)), codeNow, codeNow.plusMinutes(5), "127.0.0.1");
    // crm-regression-fix-a#1 X11：上面 3 笔被业务规则拒的不再先用掉码，都走到了"每分钟最多提交 3 次"的计数（被拦下的也算一次），第 4 笔会 429；
    // 这里清掉这位 IB 的计数（只清本人的键），让合法提交真的走到建单
    var rateKeys = redis.keys("wdr:submit:" + ib + ":*");
    if (rateKeys != null && !rateKeys.isEmpty()) redis.delete(rateKeys);
    call("POST /api/portal/withdrawals", ib, postJson("/api/portal/withdrawals",
        Map.of("chain", "TRC20", "address", wdrAddr, "amount", "10.00", "code", wdrCodeOk, "requestId", "leak-ok-withdraw"), sessionIb));
    assertThat(frozenOf(ib)).as("合法提交：冻结 10.00").isEqualByComparingTo(frozenBefore.add(new java.math.BigDecimal("10.00")));
    call("GET /api/portal/withdrawals/{requestId}", ib, getAs("/api/portal/withdrawals/leak-ok-withdraw", sessionIb));
    err("GET /api/portal/withdrawals/{requestId}", ib, getAs("/api/portal/withdrawals/leak-no-such-withdraw", sessionIb)).andExpect(status().is4xxClientError());
    call("GET /api/portal/withdrawals", ib, getAs("/api/portal/withdrawals", sessionIb));
    long wdrTxAfterSubmit = withdrawFundTxOf(ib);
    err("POST /api/portal/withdrawals/{requestId}/cancel", ib, postJson("/api/portal/withdrawals/leak-no-such-withdraw/cancel", Map.of(), sessionIb))
        .andExpect(status().is4xxClientError());
    assertThat(withdrawFundTxOf(ib)).as("撤回不存在的请求编号：不建单").isEqualTo(wdrTxAfterSubmit);
    java.math.BigDecimal frozenBeforeAnonCancel = frozenOf(ib);
    err("POST /api/portal/withdrawals/{requestId}/cancel", null, postJson("/api/portal/withdrawals/leak-ok-withdraw/cancel", Map.of()))
        .andExpect(status().is4xxClientError());
    assertThat(frozenOf(ib)).as("没登录撤回：冻结不变（单没被撤）").isEqualByComparingTo(frozenBeforeAnonCancel);
    call("POST /api/portal/withdrawals/{requestId}/cancel", ib, postJson("/api/portal/withdrawals/leak-ok-withdraw/cancel", Map.of(), sessionIb));
    assertThat(frozenOf(ib)).as("本人撤回待审出金：冻结回到出金前（#165 复审 🟡1）").isEqualByComparingTo(frozenBefore);
    call("GET /api/portal/withdrawals", ib, getAs("/api/portal/withdrawals", sessionIb));

    // B5-3 门户佣金（汇总 + 明细）：给这个 IB 放 11 条明细，按每页 10 条翻页（下一页游标也扫）；没登录 401；不是 IB 的客户 404
    long ibNodeId = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, ib);
    long commDeal0 = 880_000_000L + Math.floorMod(System.nanoTime(), 100_000_000L);
    for (int k = 0; k < 11; k++) {
      jdbc.update("INSERT INTO commission_item (deal, ib_id, layer, login, group_name, symbol, volume_raw, rate_per_lot, amount, status, server_day, settle_day, time_utc)"
          + " VALUES (?, ?, 1, ?, ?, 'EURUSD', 10000, 6.00, 6.00, 'PENDING', '2026-01-05', '2026-01-05', ?)",
          commDeal0 + k, ibNodeId, mtLogin, "real\\standard", LocalDateTime.parse("2026-01-05T10:00:00").plusSeconds(k));
    }
    call("GET /api/portal/ib/commission-summary", ib, getAs("/api/portal/ib/commission-summary", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/ib/commission-summary", null, getAs("/api/portal/ib/commission-summary")).andExpect(status().isUnauthorized());
    Cookie sessionA3 = postJson("/api/portal/auth/login", Map.of("email", aEmail, "password", "Portal-pass-10")).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
    err("GET /api/portal/ib/commission-summary", a, getAs("/api/portal/ib/commission-summary", sessionA3)).andExpect(status().isNotFound());
    String commNext = com.jayway.jsonpath.JsonPath.read(call("GET /api/portal/ib/commissions", ib, getAs("/api/portal/ib/commissions?size=10", sessionIb))
        .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(10)).andReturn().getResponse().getContentAsString(), "$.next");
    assertThat(commNext).as("11 条明细、每页 10 条：有下一页").isNotNull();
    call("GET /api/portal/ib/commissions", ib, getAs("/api/portal/ib/commissions?size=10&after=" + commNext, sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    err("GET /api/portal/ib/commissions", null, getAs("/api/portal/ib/commissions")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/commissions", ib, getAs("/api/portal/ib/commissions?after=not-a-cursor", sessionIb)).andExpect(status().isBadRequest());
    // crm-proto-gap-2 H3：按状态筛（回应带"按哪版规则"）照样扫；成交号不是数字 400
    call("GET /api/portal/ib/commissions", ib, getAs("/api/portal/ib/commissions?size=10&status=PENDING&symbol=EURUSD", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.stats.deals").value(11));
    err("GET /api/portal/ib/commissions", ib, getAs("/api/portal/ib/commissions?deal=abc", sessionIb)).andExpect(status().isBadRequest());

    // ---- 第 5 批 B5-4 提佣：只用请求编号认单，回应里不带 id、提佣单号
    jdbc.update("INSERT INTO wallet (customer_id, kind, balance, frozen, debt, version, created_at, updated_at) VALUES (?, 'COMMISSION', 20.00, 0.00, 0.00, 0,"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE balance = balance + 20.00", ib);
    String cwdCount = "SELECT COUNT(*) FROM fund_tx WHERE customer_id = ? AND type = 'COMMISSION_WITHDRAW'";
    String cwdFrozen = "SELECT frozen FROM wallet WHERE customer_id = ? AND kind = 'COMMISSION'";
    long cwdBefore = jdbc.queryForObject(cwdCount, Long.class, ib);
    java.math.BigDecimal cwdFrozenBefore = jdbc.queryForObject(cwdFrozen, java.math.BigDecimal.class, ib);
    err("POST /api/portal/ib/withdrawals", null, postJson("/api/portal/ib/withdrawals", Map.of("amount", "1.00", "requestId", "leak-anon-cwd")))
        .andExpect(status().isUnauthorized());
    assertThat(jdbc.queryForObject(cwdCount, Long.class, ib)).as("提佣 没登录：没建单").isEqualTo(cwdBefore);
    err("POST /api/portal/ib/withdrawals", ib, postJson("/api/portal/ib/withdrawals", Map.of("amount", "999.00", "requestId", "leak-over-cwd"), sessionIb))
        .andExpect(status().isConflict());
    assertThat(jdbc.queryForObject(cwdCount, Long.class, ib)).as("提佣 超过可提：没建单").isEqualTo(cwdBefore);
    assertThat(jdbc.queryForObject(cwdFrozen, java.math.BigDecimal.class, ib)).as("提佣 超过可提：没冻结").isEqualByComparingTo(cwdFrozenBefore);
    call("POST /api/portal/ib/withdrawals", ib, postJson("/api/portal/ib/withdrawals", Map.of("amount", "5.00", "requestId", "leak-ok-cwd"), sessionIb))
        .andExpect(status().isOk());
    call("GET /api/portal/ib/withdrawals", ib, getAs("/api/portal/ib/withdrawals", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/ib/withdrawals", null, getAs("/api/portal/ib/withdrawals")).andExpect(status().isUnauthorized());
    call("GET /api/portal/ib/withdrawals/{requestId}", ib, getAs("/api/portal/ib/withdrawals/leak-ok-cwd", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/ib/withdrawals/{requestId}", ib, getAs("/api/portal/ib/withdrawals/leak-none-cwd", sessionIb)).andExpect(status().isNotFound());
    java.math.BigDecimal cwdFrozenOk = jdbc.queryForObject(cwdFrozen, java.math.BigDecimal.class, ib);
    err("POST /api/portal/ib/withdrawals/{requestId}/cancel", ib, postJson("/api/portal/ib/withdrawals/leak-none-cwd/cancel", Map.of(), sessionIb))
        .andExpect(status().isNotFound());
    assertThat(jdbc.queryForObject(cwdFrozen, java.math.BigDecimal.class, ib)).as("提佣 撤回不存在的单：冻结不变").isEqualByComparingTo(cwdFrozenOk);
    assertThat(jdbc.queryForObject("SELECT status FROM fund_tx WHERE customer_id = ? AND request_id = 'leak-ok-cwd'", String.class, ib))
        .as("提佣 撤回不存在的单：别的单不动").isEqualTo("PENDING");
    call("POST /api/portal/ib/withdrawals/{requestId}/cancel", ib, postJson("/api/portal/ib/withdrawals/leak-ok-cwd/cancel", Map.of(), sessionIb))
        .andExpect(status().isOk());
    // B5-6 邀请下级 IB：邀请链接的码、邀请记录（放一张 a 被这个 IB 邀请、已驳回的单；回应扫一遍）；没登录 401；不是 IB 404
    jdbc.update("INSERT INTO ib_application (order_no, status, customer_id, source, inviter_ib_id, parent_ib_id, plan_id, draft_json, rev, reason, reject_reason,"
        + " created_at, updated_at) VALUES (?, 'REJECTED', ?, 'INVITE', ?, ?, 1, '{\"members\":[],\"rows\":[]}', 1, 'IB 邀请注册', '不符合条件', ?, ?)",
        "LK" + Math.floorMod(System.nanoTime(), 1_000_000_000_000L), a, ibNodeId, ibNodeId, LocalDateTime.parse("2026-01-05T10:00:00"),
        LocalDateTime.parse("2026-01-05T10:00:00"));
    // 邀请码先定好（#123 CI 重跑根因）：生产按 "IV" + 12 位随机大写十六进制生成（PromoRepo.inviteCodeFor），12 位碰巧全是 0～9 时
    // （概率 (10/16)^12 ≈ 1/280）就是"2～3 个大写字母 + 12 位数字"，扫描规则 LeakScan.SEQUENTIAL 按可推算的单号报出来，用例随机红。
    // 判定不放宽：这里只把码定成同一格式、带至少一个 A～F 的随机码，再核对接口回的就是它（码是 ib_node 上已有的就原样返回）。
    String inviteCode = "IV" + String.format("%011X", java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 44)) + "ABCDEF".charAt(
        java.util.concurrent.ThreadLocalRandom.current().nextInt(6));
    jdbc.update("UPDATE ib_node SET invite_code = ? WHERE id = ?", inviteCode, ibNodeId);
    // crm-funds-list#1：同一个回应多给客户注册用的推广码（IB + 8 位十六进制，到不了 SEQUENTIAL 的 12 位数字），就是 ib_node 上那个
    String promoCode = jdbc.queryForObject("SELECT promo_code FROM ib_node WHERE id = ?", String.class, ibNodeId);
    call("GET /api/portal/ib/invite-link", ib, getAs("/api/portal/ib/invite-link", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.inviteCode").value(inviteCode)).andExpect(jsonPath("$.promoCode").value(promoCode));
    err("GET /api/portal/ib/invite-link", null, getAs("/api/portal/ib/invite-link")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/invite-link", a, getAs("/api/portal/ib/invite-link", sessionA3)).andExpect(status().isNotFound());
    call("GET /api/portal/ib/invites", ib, getAs("/api/portal/ib/invites?size=10", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].status").value("REJECTED"))
        .andExpect(jsonPath("$.items[0].rejectReason").doesNotExist());
    err("GET /api/portal/ib/invites", null, getAs("/api/portal/ib/invites")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/invites", a, getAs("/api/portal/ib/invites", sessionA3)).andExpect(status().isNotFound());
    // B5-10 IB 门户：名下客户（打码）、我每手拿多少（只给自己）；没登录 401；不是 IB 404
    call("GET /api/portal/ib/customers", ib, getAs("/api/portal/ib/customers", sessionIb)).andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isArray());
    err("GET /api/portal/ib/customers", null, getAs("/api/portal/ib/customers")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/customers", a, getAs("/api/portal/ib/customers", sessionA3)).andExpect(status().isNotFound());
    err("GET /api/portal/ib/customers", ib, getAs("/api/portal/ib/customers?source=NOPE", sessionIb)).andExpect(status().isBadRequest());
    call("GET /api/portal/ib/rates", ib, getAs("/api/portal/ib/rates", sessionIb)).andExpect(status().isOk()).andExpect(jsonPath("$.columns").isArray());
    err("GET /api/portal/ib/rates", null, getAs("/api/portal/ib/rates")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/rates", a, getAs("/api/portal/ib/rates", sessionA3)).andExpect(status().isNotFound());
    // 界面改版 PR2（crm-ui-refresh#7）IB 首页概览：只回金额、个数、服务器日，不回 ib_node / 客户的自增 id；没登录 401；不是 IB 404
    call("GET /api/portal/ib/overview", ib, getAs("/api/portal/ib/overview", sessionIb)).andExpect(status().isOk()).andExpect(jsonPath("$.daily.length()").value(14));
    err("GET /api/portal/ib/overview", null, getAs("/api/portal/ib/overview")).andExpect(status().isUnauthorized());
    err("GET /api/portal/ib/overview", a, getAs("/api/portal/ib/overview", sessionA3)).andExpect(status().isNotFound());

    // crm-funds-list#1 门户资金记录（L16）：入金、人工调整（原因里故意带一个单号）、MT5 余额调整各放一张，加上前面的划转、互转、出金，
    // 回应里出现单号、自增 id 就红；人工调整的原因摘要里的单号要换成"（单号）"，MT5 余额调整不写原因（S-Q25）
    // 造的三张单用本类的时钟时刻（资金记录默认近 30 天按服务器日筛），扫完删掉（存量名单只许变短）
    int recSeq = 100_000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(800_000);
    java.time.LocalDateTime recAt = java.time.LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, provider, provider_event_id, paid_amount, to_chain, server_day, created_at, updated_at)"
        + " VALUES (?, 'DEPOSIT', 'RECEIVED', ?, 30.00, 'MAIN', 'TOPUP', ?, 30.00, 'TRC20', '2026-12-18', ?, ?)", "DEP-261218-" + recSeq, ib, "leak-evt-" + recSeq, recAt, recAt);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, adj_direction, adj_source, actual_amount, reason, server_day, created_at, updated_at)"
        + " VALUES (?, 'ADJUSTMENT', 'DONE', ?, 5.00, 'MAIN', 'ADD', 'NORMAL', 5.00, ?, '2026-12-18', ?, ?)",
        "ADJ-261218-" + recSeq, ib, "补回入金 DEP-261218-" + recSeq + " 的差额", recAt, recAt);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, mt5_deal, source, reason, server_day, created_at, updated_at)"
        + " VALUES (?, 'MT5_BALANCE', 'DONE', ?, 7.00, '9100', 'SUBTRACT', '后台内部原因：MT5 后台改了余额', '2026-12-18', ?, ?)",
        "MTA-261218-" + recSeq, ib, recAt, recAt);
    call("GET /api/portal/fund-records", ib, getAs("/api/portal/fund-records", sessionIb)).andExpect(status().isOk())
        // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：人工调整的原因不再回给门户（以前回摘要，单号换成"（单号）"）
        .andExpect(jsonPath("$.items[?(@.type == 'ADJUSTMENT')].note").value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())))
        .andExpect(jsonPath("$.items[?(@.type == 'MT5_BALANCE')].amount").value("-7.00"))
        .andExpect(jsonPath("$.items[?(@.type == 'MT5_BALANCE')].note").value(org.hamcrest.Matchers.contains(org.hamcrest.Matchers.nullValue())));
    err("GET /api/portal/fund-records", null, getAs("/api/portal/fund-records")).andExpect(status().isUnauthorized());
    err("GET /api/portal/fund-records", ib, getAs("/api/portal/fund-records?span=99d", sessionIb)).andExpect(status().isBadRequest());
    err("GET /api/portal/fund-records", ib, getAs("/api/portal/fund-records?q=" + "a".repeat(129), sessionIb)).andExpect(status().isBadRequest());
    assertThat(jdbc.update("DELETE FROM fund_tx WHERE tx_no IN (?, ?, ?)", "DEP-261218-" + recSeq, "ADJ-261218-" + recSeq, "MTA-261218-" + recSeq))
        .as("资金记录造的三张单扫完删掉").isEqualTo(3);

    // crm-proto-gap#1 第 2 项 门户消息：列表（前面入金、出金、IB 等已经给这几位写过站内信）、未读数、标已读；回应不带 id、事件码、客户号
    call("GET /api/portal/notices", ib, getAs("/api/portal/notices", sessionIb)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray())
        .andExpect(jsonPath("$.items[0].id").doesNotExist()).andExpect(jsonPath("$.items[0].event").doesNotExist());
    err("GET /api/portal/notices", null, getAs("/api/portal/notices")).andExpect(status().isUnauthorized());
    call("GET /api/portal/notices/unread", ib, getAs("/api/portal/notices/unread", sessionIb)).andExpect(status().isOk());
    err("GET /api/portal/notices/unread", null, getAs("/api/portal/notices/unread")).andExpect(status().isUnauthorized());
    call("POST /api/portal/notices/read", ib, postJson("/api/portal/notices/read", Map.of(), sessionIb)).andExpect(status().isOk());
    err("POST /api/portal/notices/read", ib, postJson("/api/portal/notices/read", Map.of("upTo", "x"), sessionIb)).andExpect(status().isBadRequest());

    // ---- 路由表里的门户接口：都写了 HTTP 方法、都调过、每个都有一次出错调用
    LeakScan.Portal portal = LeakScan.portal(mappings.getHandlerMethods().keySet());
    assertThat(portal.endpoints()).as("路由表里找得到门户接口").isNotEmpty();
    assertThat(portal.noMethod()).as("门户接口要写明 HTTP 方法（不写就什么方法都接，这里的清单查不全）").isEmpty();
    Set<String> called = new TreeSet<>();
    Set<String> failedOnce = new TreeSet<>();
    for (Call c : calls) {
      called.add(c.endpoint());
      if (c.errorCase()) failedOnce.add(c.endpoint());
    }
    assertThat(called).as("门户接口要全部调到（新接口请加进这条测试）").containsAll(portal.endpoints());
    // 正常调用必须是 2xx（#165 复审 🟡1：门户撤回待审出金回 500，这里只扫编号、不看状态码，把它掩盖了）。
    // 例外只有 NO_EXTERNAL 里登记的：测试里没配 MT5 网关 / TopUP，回什么由实现定，逐个写明状态码
    List<String> non2xx = new ArrayList<>();
    for (Call c : calls) {
      int st = c.res().getStatus();
      if (!c.errorCase() && (st < 200 || st > 299)) non2xx.add(c.endpoint() + " " + st + " " + errorCode(c.res()));
    }
    assertThat(non2xx).as("正常调用不是 2xx（错误路径用 err；没配外部服务的登记在 NO_EXTERNAL）").containsExactlyInAnyOrderElementsOf(NO_EXTERNAL);
    assertThat(failedOnce).as("每个门户接口至少一次出错调用").containsAll(portal.endpoints());

    // ---- 扫
    Map<Long, String> nos = new LinkedHashMap<>();
    for (long id : List.of(ib, a, b)) nos.put(id, noOf(id));
    assertThat(nos.values()).as("B0 起新注册的都是新格式").allSatisfy(n -> assertThat(CustomerNo.isNew(n)).as(n).isTrue());
    Set<String> found = new LinkedHashSet<>();
    for (Call c : calls) {
      LeakScan.scanBody(c.endpoint(), c.res().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), c.self(), nos, sentRequestIds, found);
      LeakScan.scanHeaders(c.endpoint(), c.res(), c.self(), nos, found);
    }
    Map<String, Long> people = Map.of(ibEmail, ib, aEmail, a, bEmail, b);
    for (var e : people.entrySet()) {
      String who = e.getValue() == ib ? "IB" : e.getValue() == a ? "A" : "B";
      for (var m : mailsTo(e.getKey())) scanMail("mail→" + who, e.getKey(), decoded(m), e.getValue(), nos, found);
      for (var n : jdbc.queryForList("SELECT title_zh, title_en, body_zh, body_en FROM customer_notice WHERE customer_id = ?", e.getValue())) {
        for (Object v : n.values()) LeakScan.scanText("notice→" + who, String.valueOf(v), e.getValue(), nos, found);
      }
    }
    // B2-3：门户不出现 MT5 组名（原样或 JSON 转义后的反斜杠），只给我方的类型代码 / 名称
    List<String> groups = jdbc.queryForList("SELECT mt_group FROM mt_account_type UNION SELECT group_name FROM mt_account WHERE customer_id = ?", String.class, ib);
    assertThat(groups).as("有组名可查").isNotEmpty();
    for (Call c : calls) {
      String body = c.res().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
      for (String g : groups) {
        assertThat(body).as(c.endpoint() + " 回应里不能有 MT5 组名 " + g).doesNotContain(g).doesNotContain(g.replace("\\", "\\\\"));
      }
    }
    Set<String> unexpected = new TreeSet<>(found);
    unexpected.removeAll(PENDING.keySet());
    assertThat(unexpected).as("对外出现了可推算的编号 / 内部 id / 别人的客户号").isEmpty();
    assertThat(found).as("PENDING 里的已经修好了：把那一行删掉").containsAll(PENDING.keySet());
  }

  @Test
  @DisplayName("C162 PR #31 🟡5、B1 核对 🟡3 PENDING 只许删不许加：键和写死的基线完全一样（修好的两边一起删；基线只能变少由 check-leak-baseline 管）")
  void PENDING等于基线() {
    assertThat(new TreeSet<>(PENDING.keySet())).as("PENDING 的键 = 基线").isEqualTo(new TreeSet<>(BASELINE));
  }

  @Autowired
  org.springframework.context.ApplicationContext ctx;

  @Test
  @DisplayName("B1 核对 🟡1 门户路径上没有函数式路由（RouterFunction 不在注解路由表里，\"每个门户接口都调到\"管不到它）：容器里所有 RouterFunction 和 RouterFunctionMapping 都查")
  void 门户没有函数式路由() {
    List<String> bad = new ArrayList<>();
    for (var e : ctx.getBeansOfType(org.springframework.web.servlet.function.RouterFunction.class).entrySet()) {
      for (String b : LeakScan.functionalPortalRoutes(e.getValue())) bad.add(e.getKey() + "：" + b);
    }
    for (var e : ctx.getBeansOfType(org.springframework.web.servlet.function.support.RouterFunctionMapping.class).entrySet()) {
      var fn = e.getValue().getRouterFunction();
      if (fn != null) for (String b : LeakScan.functionalPortalRoutes(fn)) bad.add(e.getKey() + "：" + b);
    }
    assertThat(bad).isEmpty();
  }

  /**
   * 一封邮件：先按文本扫；出现别人的客户号时拆细到"哪个模板的哪个变量"（🟡5）。模板按发件箱里同一收件人、同一主题那封的 kind 认，
   * 模板原文取当前版本的中英主题和正文。
   */
  void scanMail(String where, String to, String text, Long self, Map<Long, String> nos, Set<String> found) {
    Set<String> local = new LinkedHashSet<>();
    LeakScan.scanText(where, text, self, nos, local);
    for (String f : local) {
      if (!f.startsWith("OTHER_NO ")) {
        found.add(f);
        continue;
      }
      int nl = text.indexOf('\n');
      String subject = nl < 0 ? text : text.substring(0, nl);
      List<String> kinds = jdbc.queryForList("SELECT DISTINCT kind FROM mail_outbox WHERE LOWER(to_addr) = ? AND subject = ?", String.class,
          to.toLowerCase(Locale.ROOT), subject);
      if (kinds.size() != 1) {
        found.add("OTHER_NO " + where + " 认不出模板" + kinds);
        continue;
      }
      List<String> parts = new ArrayList<>();
      for (TemplateKey k : TemplateKey.values()) {
        if (!k.kind.equals(kinds.getFirst())) continue;
        for (var row : jdbc.queryForList("SELECT subject, body FROM notify_template WHERE template_key = ? AND version = (SELECT MAX(version) FROM notify_template"
            + " WHERE template_key = ?)", k.name(), k.name())) {
          parts.add((String) row.get("subject"));
          parts.add((String) row.get("body"));
        }
      }
      for (var e : nos.entrySet()) {
        if (e.getKey().equals(self) || !LeakScan.norm(text).contains(LeakScan.norm(e.getValue()))) continue;
        for (String v : LeakScan.varsHolding(parts, text, e.getValue())) found.add("OTHER_NO " + where + " " + kinds.getFirst() + "{" + v + "}");
      }
    }
  }

  @Test
  @DisplayName("C162 B0 客户号不是身份凭证（启发式，只看名字）：门户接口没有一个以客户号作入参（参数名、@RequestParam、@PathVariable、请求体 record 的字段）")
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
        PathVariable pv = p.getParameterAnnotation(PathVariable.class);
        if (pv != null) names.add(pv.value());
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
