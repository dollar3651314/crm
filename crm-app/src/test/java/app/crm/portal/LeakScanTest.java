package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.Cookie;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;

/**
 * {@link LeakScan} 的反例（PR #31 审查 🟡1～🟡3、🟡5 的绕过写法逐条复现：每条在旧扫描下是绿的，现在必须被认出来）。不连库、不起 Spring。
 * B1 起加上 PR #31 事后核对的 🟡1（函数式路由）、🟡2（分隔符 {@code _./}、URL 编码）、🟡5（随机令牌误报）；审查点名的每种写法再补两种同类写法。
 *
 * <p><b>查不到</b>（扫描只认字面，这些靠审查）：
 * <ul>
 *   <li>Base64（或别的编码、加密、哈希）后的号：{@code QzhNM1FaN0tEMlg2}；</li>
 *   <li>把一个号拆进几个字段：{@code {"a":"C8M3","b":"QZ7KD2X6"}}，每个字段单看都不是号；</li>
 *   <li>内部 id 放在不像 id 的键名下：{@code {"owner":12}}、{@code {"ref":12}}、{@code {"seq":12}}（键名规则只认 id / ids 结尾）；</li>
 *   <li>小写前缀又不带分隔符的旧号：{@code kh261209000001}（为了不和小写十六进制令牌撞，见 {@link LeakScan#SEQUENTIAL}）。</li>
 * </ul>
 */
class LeakScanTest {
  static final long SELF = 1L;
  static final long OTHER = 2L;
  /** 本人和别人的客户号（都是有效的新格式） */
  static final Map<Long, String> NOS = Map.of(SELF, "C0000000000Z", OTHER, "C8M3QZ7KD2X6");

  static Set<String> body(String body) {
    Set<String> found = new LinkedHashSet<>();
    LeakScan.scanBody("GET /api/portal/x", body, SELF, NOS, found);
    return found;
  }

  static Set<String> headers(MockHttpServletResponse res) {
    Set<String> found = new LinkedHashSet<>();
    LeakScan.scanHeaders("GET /api/portal/x", res, SELF, NOS, found);
    return found;
  }

  static Set<String> text(String t) {
    Set<String> found = new LinkedHashSet<>();
    LeakScan.scanText("mail→A", t, SELF, NOS, found);
    return found;
  }

  static Set<String> sent(String body, String... requestIds) {
    Set<String> found = new LinkedHashSet<>();
    LeakScan.scanBody("GET /api/portal/x", body, SELF, NOS, Set.of(requestIds), found);
    return found;
  }

  @Test
  @DisplayName("#165 复审（方案 A）：requestId 的值等于契约测试自己发过的请求编号才不报；服务端生成的（r-1234 这种非纯数字的也算）、没发过的、数字、空串、对象照样报；别的键名写法照样报；值里有别人的客户号照样报")
  void 客户自带的请求编号() {
    assertThat(sent("{\"requestId\":\"leak-ok-withdraw\"}", "leak-ok-withdraw")).isEmpty();
    // 反例：服务端生成、非纯数字（以前按"非纯数字就放行"会漏）
    assertThat(sent("{\"requestId\":\"r-1234\"}", "leak-ok-withdraw")).containsExactly("KEY GET /api/portal/x requestId");
    assertThat(body("{\"requestId\":\"leak-ok-withdraw\"}")).as("没告诉扫描器发过什么 = 一个都不放").containsExactly("KEY GET /api/portal/x requestId");
    assertThat(sent("{\"requestId\":12345}", "12345")).as("数字不是字符串，不算客户发的").containsExactly("KEY GET /api/portal/x requestId");
    assertThat(sent("{\"requestId\":\"\"}", "leak-ok-withdraw")).containsExactly("KEY GET /api/portal/x requestId");
    assertThat(sent("{\"requestId\":{\"a\":1}}", "leak-ok-withdraw")).contains("KEY GET /api/portal/x requestId");
    assertThat(sent("{\"requestid\":\"abc\"}", "abc")).containsExactly("KEY GET /api/portal/x requestid");
    assertThat(sent("{\"request_id\":\"abc\"}", "abc")).containsExactly("KEY GET /api/portal/x request_id");
    assertThat(sent("{\"orderRequestId\":\"abc\"}", "abc")).containsExactly("KEY GET /api/portal/x orderRequestId");
    assertThat(sent("{\"requestId\":\"x-C8M3QZ7KD2X6\"}", "x-C8M3QZ7KD2X6")).as("放过的是键名，值照样扫").containsExactly("OTHER_NO GET /api/portal/x");
  }

  @Test
  @DisplayName("🟡1 审查的 probe：@RequestMapping 不写方法的门户接口进 noMethod（契约测试直接红）；写了方法的照常进清单，非门户的不管")
  void 不写方法的接口() {
    var probe = RequestMappingInfo.paths("/api/portal/probe").build();
    var get = RequestMappingInfo.paths("/api/portal/me").methods(RequestMethod.GET).build();
    var admin = RequestMappingInfo.paths("/api/admin/x").build();
    var p = LeakScan.portal(List.of(probe, get, admin));
    assertThat(p.noMethod()).containsExactly("/api/portal/probe");
    assertThat(p.endpoints()).containsExactly("GET /api/portal/me");
    assertThat(LeakScan.portal(List.of(get)).noMethod()).isEmpty();
  }

  @Test
  @DisplayName("🟡1 审查的 probe 返回的正文：customerId 和旧号都被认出来")
  void probe的正文() {
    assertThat(body("{\"customerId\":12,\"customerNo\":\"KH-261209-000001\"}"))
        .contains("KEY GET /api/portal/x customerId", "SEQUENTIAL GET /api/portal/x");
  }

  @Test
  @DisplayName("🟡2 键名不分大小写、_id 结尾也认：customer_id、ownerSalesID、CUSTOMER_ID、customerIds、嵌在数组里的对象")
  void 键名() {
    assertThat(body("{\"customer_id\":1}")).containsExactly("KEY GET /api/portal/x customer_id");
    assertThat(body("{\"ownerSalesID\":1}")).containsExactly("KEY GET /api/portal/x ownerSalesID");
    assertThat(body("{\"CUSTOMER_ID\":1}")).containsExactly("KEY GET /api/portal/x CUSTOMER_ID");
    assertThat(body("{\"a\":[{\"customerIds\":[1,2]}]}")).containsExactly("KEY GET /api/portal/x customerIds");
    assertThat(body("{\"name\":\"x\",\"email\":\"a@b.test\"}")).isEmpty();
  }

  @Test
  @DisplayName("🟡2 traceId 例外只认随机 32 位十六进制或 null")
  void traceId() {
    assertThat(body("{\"traceId\":null}")).isEmpty();
    assertThat(body("{\"traceId\":\"0123456789abcdef0123456789abcdef\"}")).isEmpty();
    assertThat(body("{\"traceId\":42}")).containsExactly("KEY GET /api/portal/x traceId 不是随机 UUID");
    assertThat(body("{\"traceId\":\"KH-261209-000001\"}")).contains("KEY GET /api/portal/x traceId 不是随机 UUID");
  }

  @Test
  @DisplayName("🟡2 顶层是数组的正文也扫（键名、别人的号）")
  void 顶层数组() {
    assertThat(body("[{\"id\":1}]")).containsExactly("KEY GET /api/portal/x id");
    assertThat(body("[\"C8M3QZ7KD2X6\"]")).containsExactly("OTHER_NO GET /api/portal/x");
  }

  @Test
  @DisplayName("🟡2 不是 JSON 的正文按文本扫（纯文本、HTML、CSV、半截 JSON）")
  void 非JSON正文() {
    assertThat(body("customer C8M3QZ7KD2X6")).containsExactly("OTHER_NO GET /api/portal/x");
    assertThat(body("<p>KH-261209-000001</p>")).containsExactly("SEQUENTIAL GET /api/portal/x");
    assertThat(body("no,name\nC8M3QZ7KD2X6,x")).containsExactly("OTHER_NO GET /api/portal/x");
    assertThat(body("{\"a\": \"C8M3QZ7KD2X6\"")).containsExactly("OTHER_NO GET /api/portal/x");
    assertThat(body("ok C0000000000Z")).as("本人的号不算").isEmpty();
  }

  @Test
  @DisplayName("🟡3 所有响应头都扫：X-Debug、Content-Disposition 里的别人的号、旧号；X-Customer-Id 这种头名；X-Trace-Id 值不随机")
  void 响应头() {
    var r1 = new MockHttpServletResponse();
    r1.addHeader("X-Debug", "owner=C8M3QZ7KD2X6");
    assertThat(headers(r1)).containsExactly("OTHER_NO HEADER GET /api/portal/x X-Debug");
    var r2 = new MockHttpServletResponse();
    r2.addHeader("Content-Disposition", "attachment; filename=\"KH-261209-000001.pdf\"");
    assertThat(headers(r2)).containsExactly("SEQUENTIAL HEADER GET /api/portal/x Content-Disposition");
    var r3 = new MockHttpServletResponse();
    r3.addHeader("X-Customer-Id", "12");
    assertThat(headers(r3)).containsExactly("HEADER_KEY GET /api/portal/x X-Customer-Id");
    var r4 = new MockHttpServletResponse();
    r4.addHeader("X-Trace-Id", "12");
    assertThat(headers(r4)).containsExactly("HEADER GET /api/portal/x X-Trace-Id 不是随机 UUID");
    var ok = new MockHttpServletResponse();
    ok.addHeader("X-Trace-Id", "0123456789abcdef0123456789abcdef");
    ok.addCookie(new Cookie("crm_portal", "abc"));
    ok.addHeader("Content-Type", "application/json");
    assertThat(headers(ok)).isEmpty();
  }

  @Test
  @DisplayName("🟡3 别人的号的各种写法都认：小写、连字符分段、空格分段、混合、全角、点和斜杠分段；旧号小写、去掉连字符也认")
  void 号的写法() {
    for (String t : List.of("c8m3qz7kd2x6", "C8M3-QZ7K-D2X6", "c8m3-qz7k-d2x6", "C8M3 QZ7K D2X6", "C8M3 QZ7K D2X6", "c8M3 qz7k-D2x6",
        "Ｃ８Ｍ３ＱＺ７ＫＤ２Ｘ６", "C8M3.QZ7K.D2X6", "C8M3/QZ7K/D2X6")) {
      assertThat(text("新客户 " + t + " 已注册")).as(t).containsExactly("OTHER_NO mail→A");
    }
    assertThat(text("kh-261209-000001")).containsExactly("SEQUENTIAL mail→A");
    assertThat(text("KH261209000001")).containsExactly("SEQUENTIAL mail→A");
    assertThat(text("KH 261209 000001")).containsExactly("SEQUENTIAL mail→A");
    assertThat(text("你的客户号 C000 0000 000Z")).as("本人的号").isEmpty();
    assertThat(text("2026-12-09 08:00:00")).isEmpty();
  }

  @Test
  @DisplayName("🟡5 邮件里别人的号落在模板的哪个变量：customerNo / promoCode / 模板原文 / 模板之外 / 模板对不上")
  void 模板变量() {
    List<String> parts = List.of("你的推广链接带来新客户 {customerNo}", "新客户 {customerNo} 已注册。推广码：{promoCode}。");
    String no = "C8M3QZ7KD2X6";
    assertThat(LeakScan.varsHolding(parts, "你的推广链接带来新客户 C8M3 QZ7K D2X6\n新客户 C8M3 QZ7K D2X6 已注册。推广码：IB1。", no))
        .containsExactly("customerNo");
    assertThat(LeakScan.varsHolding(parts, "你的推广链接带来新客户 某某\n新客户 某某 已注册。推广码：c8m3-qz7k-d2x6。", no)).containsExactly("promoCode");
    assertThat(LeakScan.varsHolding(List.of("固定 C8M3QZ7KD2X6 {x}"), "固定 C8M3QZ7KD2X6 y", no)).containsExactly("（模板原文）");
    assertThat(LeakScan.varsHolding(parts, "你的推广链接带来新客户 某某\n结尾 C8M3QZ7KD2X6", no)).containsExactly("（模板外）");
    assertThat(LeakScan.varsHolding(List.of("完全不一样的模板 {a}。"), "C8M3QZ7KD2X6", no)).containsExactly("?");
  }
  @Test
  @DisplayName("B1 核对 🟡2 单号分隔符：下划线、点、斜杠也认（每种再补大小写混写、不换行空格）；日期时间、电话不算")
  void 单号分隔符() {
    for (String t : List.of("KH_261209_000001", "KH.261209.000001", "KH/261209/000001", "kh_261209_000001", "Kh.261209/000001", "KH\u00A0261209\u00A0000001",
        "DP-261209-000123")) {
      assertThat(text("单号 " + t + " 已受理")).as(t).containsExactly("SEQUENTIAL mail→A");
    }
    assertThat(text("2026-12-09 08:00:00")).isEmpty();
    assertThat(text("+66 812345678901")).isEmpty();
  }

  @Test
  @DisplayName("B1 核对 🟡2 比对前先 URL 解码：%XX 写法、只编码分隔符、编码两层、加号；旧号同样；解不开的 % 不报错")
  void URL编码() {
    for (String t : List.of("%43%38%4D%33%51%5A%37%4B%44%32%58%36", "C8M3%2DQZ7K%2DD2X6", "%2543%2538M3QZ7KD2X6", "c8m3%20qz7k%20d2x6",
        "owner%3DC8M3QZ7KD2X6")) {
      assertThat(text("x?q=" + t)).as(t).containsExactly("OTHER_NO mail→A");
    }
    assertThat(text("x?no=KH%2D261209%2D000001")).containsExactly("SEQUENTIAL mail→A");
    assertThat(text("x?no=kh%5F261209%5F000001")).containsExactly("SEQUENTIAL mail→A");
    assertThat(text("100% 完成，C0000000000Z")).as("半截 % + 本人的号").isEmpty();
    assertThat(text("%E4%BD%A0%E5%A5%BD")).isEmpty();
  }

  @Test
  @DisplayName("B1 核对 🟡2 查不到的写法（文件头清单）真的查不到：Base64、拆进几个字段、不像 id 的键名——写在这里是为了清单和实际一致")
  void 查不到的写法() {
    String b64 = java.util.Base64.getEncoder().encodeToString("C8M3QZ7KD2X6".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    assertThat(body("{\"x\":\"" + b64 + "\"}")).isEmpty();
    assertThat(body("{\"a\":\"C8M3\",\"b\":\"QZ7KD2X6\"}")).isEmpty();
    assertThat(body("{\"owner\":12,\"ref\":13,\"seq\":14}")).isEmpty();
    assertThat(text("kh261209000001")).isEmpty();
  }

  @Test
  @DisplayName("B1 核对 🟡5 随机令牌不误报：小写十六进制（会话、推广 Cookie 的格式）和 Base64URL（后台令牌）各 20 万个，放在 Set-Cookie 里扫，命中 0；旧写法对同一批有命中")
  void 随机令牌不误报() {
    java.security.SecureRandom rnd = new java.security.SecureRandom();
    java.util.HexFormat hex = java.util.HexFormat.of();
    java.util.regex.Pattern old = java.util.regex.Pattern.compile("(?<![A-Za-z0-9])[A-Za-z]{2,3}[-\\s\\u00A0]?\\d{6}[-\\s\\u00A0]?\\d{6,}(?![0-9])");
    int hits = 0;
    int oldHits = 0;
    for (int i = 0; i < 200_000; i++) {
      byte[] b = new byte[32];
      rnd.nextBytes(b);
      // 开头固定成"两个 a～f 字母 + 12 位数字"的一半样本：专门造旧写法会撞的令牌
      String h = hex.formatHex(b);
      if (i % 2 == 0) h = "ab" + String.format("%012d", Math.floorMod(rnd.nextLong(), 1_000_000_000_000L)) + h.substring(14);
      String cookie = "crm_portal=" + h + "; Path=/; HttpOnly; SameSite=Lax";
      String b64 = "crm_admin=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b) + "; Path=/";
      if (LeakScan.SEQUENTIAL.matcher(cookie).find()) hits++;
      if (LeakScan.SEQUENTIAL.matcher(b64).find()) hits++;
      if (old.matcher(cookie).find()) oldHits++;
    }
    assertThat(hits).isZero();
    assertThat(oldHits).as("旧写法确实会撞（证明这条测试测得到）").isPositive();
    // 同时大写前缀照样认
    assertThat(text("KH261209000001")).containsExactly("SEQUENTIAL mail→A");
  }

  static org.springframework.web.servlet.function.ServerResponse ok(org.springframework.web.servlet.function.ServerRequest r) {
    return org.springframework.web.servlet.function.ServerResponse.ok().build();
  }

  @Test
  @DisplayName("B1 核对 🟡1 函数式路由：门户路径上的（直接写、嵌套拼出来、通配能长成、大小写）报；看不出路径的（自定义谓词、或、非、静态资源）也报；后台路径不报")
  void 函数式路由() {
    var GET = (java.util.function.Function<String, org.springframework.web.servlet.function.RequestPredicate>) org.springframework.web.servlet.function.RequestPredicates::GET;
    var path = (java.util.function.Function<String, org.springframework.web.servlet.function.RequestPredicate>) org.springframework.web.servlet.function.RequestPredicates::path;
    java.util.Map<String, org.springframework.web.servlet.function.RouterFunction<?>> bad = new java.util.LinkedHashMap<>();
    bad.put("直接写", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/api/portal/x"), LeakScanTest::ok));
    bad.put("嵌套拼出来", org.springframework.web.servlet.function.RouterFunctions.nest(path.apply("/api"),
        org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/portal/x"), LeakScanTest::ok)));
    bad.put("两层嵌套", org.springframework.web.servlet.function.RouterFunctions.nest(path.apply("/api"),
        org.springframework.web.servlet.function.RouterFunctions.nest(path.apply("/portal"),
            org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/x"), LeakScanTest::ok))));
    bad.put("通配", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/{seg}/portal/x"), LeakScanTest::ok));
    bad.put("全通配", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/**"), LeakScanTest::ok));
    bad.put("大小写", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/API/Portal/x"), LeakScanTest::ok));
    bad.put("自定义谓词", org.springframework.web.servlet.function.RouterFunctions.route(r -> true, LeakScanTest::ok));
    bad.put("或", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/api/admin/x").or(GET.apply("/api/admin/y")), LeakScanTest::ok));
    bad.put("非", org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/api/admin/x").negate(), LeakScanTest::ok));
    bad.put("没有路径", org.springframework.web.servlet.function.RouterFunctions.route(org.springframework.web.servlet.function.RequestPredicates.method(
        org.springframework.http.HttpMethod.GET), LeakScanTest::ok));
    bad.put("静态资源", org.springframework.web.servlet.function.RouterFunctions.resources("/static/**",
        new org.springframework.core.io.ClassPathResource("static/")));
    bad.put("嵌套用自定义谓词", org.springframework.web.servlet.function.RouterFunctions.nest(r -> true,
        org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/x"), LeakScanTest::ok)));
    // 自定义谓词能改写嵌套里看到的路径（RequestPredicate.nest 可以返回换了路径的请求），所以和路径"且"在一起也算看不出
    bad.put("嵌套谓词带自定义部分", org.springframework.web.servlet.function.RouterFunctions.nest(path.apply("/api/admin").and(r -> true),
        org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/x"), LeakScanTest::ok)));
    for (var e : bad.entrySet()) assertThat(LeakScan.functionalPortalRoutes(e.getValue())).as(e.getKey()).isNotEmpty();
    var fine = org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/api/admin/x"), LeakScanTest::ok)
        .and(org.springframework.web.servlet.function.RouterFunctions.nest(path.apply("/api/admin"),
            org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/y").and(
                org.springframework.web.servlet.function.RequestPredicates.accept(org.springframework.http.MediaType.APPLICATION_JSON)), LeakScanTest::ok)))
        .and(org.springframework.web.servlet.function.RouterFunctions.route(GET.apply("/api/ping"), LeakScanTest::ok));
    assertThat(LeakScan.functionalPortalRoutes(fine)).isEmpty();
  }
}
