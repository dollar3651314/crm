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
}
