package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * IB 门户「推广链接」页的客户注册链接（crm-funds-list#1，Amos 2026-12-29"IB 推广链接补做"）：
 * {@code GET /api/portal/ib/invite-link} 多给 {@code promoCode}（以前只在后台客户档案里看得到），就是注册归属用的那个码。
 * 主流程：IB 拿到码 → 客户点 /r/码（{@code GET /api/portal/auth/promo} 写 Cookie）→ 注册 → 归到这个 IB 名下，IB 的"名下客户"里有他。
 * 意外：码无效 / IB 节点停用 / IB 账号禁用按自然流量；非 IB 拿链接 404 NOT_IB；已注册的客户点链接不改归属；
 * 点了两个 IB 的链接以最后一次有效的为准（PromoCodes：手填优先，链接最后一次为准，30 天）。
 */
class PortalIbPromoLinkTest extends PortalTestSupport {
  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  /** 本类造的客户、IB 节点、推广链接记录在类结束时删掉（arch/LeftoverRowsGuard） */
  @org.junit.jupiter.api.BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @org.junit.jupiter.api.AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  record Ib(long customerId, long node, String email, Cookie session) {}

  private Cookie login(String email) throws Exception {
    return postJson("/api/portal/auth/login", Map.of("email", email, "password", PASSWORD)).andExpect(status().isOk())
        .andReturn().getResponse().getCookie("crm_portal");
  }

  /** 已认证客户升成 IB（推广码留空，第一次打开推广链接页时生成） */
  private Ib ib(String prefix) throws Exception {
    String email = uniqueEmail(prefix);
    long id = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    jdbc.update("UPDATE customer SET name = ? WHERE id = ?", "Promo " + prefix, id);
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, NULL, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", id);
    long node = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, id);
    return new Ib(id, node, email, login(email));
  }

  private String promoCodeOf(Ib ib) throws Exception {
    JsonNode l = body(getAs("/api/portal/ib/invite-link", ib.session()).andExpect(status().isOk()));
    return l.get("promoCode").asString();
  }

  /** 点推广链接：落地页调 /promo；码有效回 ok:true 并写 crm_promo Cookie（返回它），无效回 ok:false、不写 Cookie（返回 null） */
  private Cookie click(String code) throws Exception {
    var r = getAs("/api/portal/auth/promo?code=" + code).andExpect(status().isOk()).andReturn().getResponse();
    return r.getCookie("crm_promo");
  }

  /** 注册（照门户注册页：推广码没改过就不提交，只带 Cookie） */
  private void register(String email, Cookie promo) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", codeSentTo(email));
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "推广客户");
    m.put("terms", true);
    m.put("risk", true);
    if (promo == null) postJson("/api/portal/auth/register", m).andExpect(status().isOk());
    else postJson("/api/portal/auth/register", m, promo).andExpect(status().isOk());
  }

  private Map<String, Object> row(String email) {
    return jdbc.queryForMap("SELECT id, ref_source, parent_ib_id, promo_code FROM customer WHERE email_lc = ?", email.toLowerCase());
  }

  @Test
  @DisplayName("AC-01-01 IB 推广链接主流程：推广链接页拿到客户注册用的推广码（IB + 8 位十六进制，第一次打开生成、再打开不变，和 ib_node 上的一致）→ 客户点 /r/码 注册 → 上级是这个 IB、来源推广链接 → IB 的名下客户里有他（打码）")
  void 主流程() throws Exception {
    Ib ib = ib("plink");
    String code = promoCodeOf(ib);
    assertThat(code).matches("IB[0-9A-F]{8}");
    assertThat(promoCodeOf(ib)).as("再打开还是同一个码").isEqualTo(code);
    assertThat(jdbc.queryForObject("SELECT promo_code FROM ib_node WHERE id = ?", String.class, ib.node())).isEqualTo(code);
    JsonNode link = body(getAs("/api/portal/ib/invite-link", ib.session()));
    assertThat(link.get("inviteCode").asString()).as("邀请下级 IB 的码照旧").matches("IV[0-9A-F]{12}");
    assertThat(link.propertyNames()).containsExactlyInAnyOrder("inviteCode", "promoCode");

    assertThat(body(getAs("/api/portal/ib/customers?size=50", ib.session())).get("items")).as("注册前名下没有客户").isEmpty();
    String email = uniqueEmail("viaplink");
    Cookie promo = click(code);
    assertThat(promo).as("有效的码写 Cookie").isNotNull();
    register(email, promo);
    Map<String, Object> c = row(email);
    assertThat(((Number) c.get("parent_ib_id")).longValue()).isEqualTo(ib.customerId());
    assertThat(c.get("ref_source")).isEqualTo("PROMO_LINK");
    assertThat(c.get("promo_code")).isEqualTo(code);

    JsonNode mine = body(getAs("/api/portal/ib/customers?size=50", ib.session()).andExpect(status().isOk()));
    assertThat(mine.get("items")).as("新 IB 名下只有这一位：" + mine).hasSize(1);
    JsonNode r = mine.get("items").get(0);
    assertThat(r.get("email").asString()).as("打码邮箱").isEqualTo(email.charAt(0) + "***" + email.substring(email.indexOf('@')));
    assertThat(r.get("source").asString()).isEqualTo("DIRECT");
    assertThat(mine.toString()).as("名下客户不给邮箱原文").doesNotContain(email);
  }

  @Test
  @DisplayName("AC-01-04 推广链接的意外：码不存在 / 格式不对回 ok:false、不写 Cookie，注册按自然流量；IB 节点停用、IB 客户账号禁用，同一个码也按无效；非 IB 拿推广链接 404 NOT_IB、没登录 401")
  void 意外() throws Exception {
    assertThat(click("IB00000000")).as("不存在的码").isNull();
    assertThat(click("not-a-code")).as("格式不对").isNull();
    String e1 = uniqueEmail("viabad");
    register(e1, null);
    assertThat(row(e1).get("ref_source")).isEqualTo("NATURAL");
    assertThat(row(e1).get("parent_ib_id")).isNull();

    Ib off = ib("ploff");
    String offCode = promoCodeOf(off);
    jdbc.update("UPDATE ib_node SET status = 'DISABLED' WHERE id = ?", off.node());
    getAs("/api/portal/auth/promo?code=" + offCode).andExpect(jsonPath("$.ok").value(false));
    getAs("/api/portal/ib/invite-link", off.session()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_IB"));

    Ib dis = ib("pldis");
    String disCode = promoCodeOf(dis);
    Cookie before = click(disCode);
    assertThat(before).isNotNull();
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", dis.customerId());
    getAs("/api/portal/auth/promo?code=" + disCode).andExpect(jsonPath("$.ok").value(false));
    String e2 = uniqueEmail("viadis");
    register(e2, before);
    assertThat(row(e2).get("parent_ib_id")).as("禁用前点的链接，注册时 IB 已禁用：自然流量").isNull();
    assertThat(row(e2).get("ref_source")).isEqualTo("NATURAL");

    String plain = uniqueEmail("plnotib");
    long plainId = seedVerifiedCustomer(plain, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Cookie plainSession = login(plain);
    getAs("/api/portal/ib/invite-link", plainSession).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_IB"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE customer_id = ?", Long.class, plainId)).as("非 IB 打开推广链接页不会生出 IB 节点和码").isZero();
    getAs("/api/portal/ib/invite-link").andExpect(status().isUnauthorized());
  }

  @Test
  @DisplayName("AC-01-05 已注册的客户再点推广链接：不改上级（链接只在注册时用）；同一邮箱再注册 409 EMAIL_TAKEN")
  void 已注册再点() throws Exception {
    Ib ib = ib("plreg");
    String code = promoCodeOf(ib);
    String email = uniqueEmail("plold");
    long old = seedVerifiedCustomer(email, PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    Cookie session = login(email);
    getAs("/api/portal/auth/promo?code=" + code, session).andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, old)).isNull();
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", "TH")).andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("EMAIL_TAKEN"));
    assertThat(jdbc.queryForObject("SELECT parent_ib_id FROM customer WHERE id = ?", Long.class, old)).as("还是没有上级").isNull();
  }

  @Test
  @DisplayName("一个客户先后点了两个 IB 的推广链接：以最后一次点的有效链接为准（浏览器里 Cookie 被后一次换掉）；后一次点的是无效码不动 Cookie，仍归前一个；手填推广码优先于链接")
  void 两个IB() throws Exception {
    Ib a = ib("pla");
    Ib b = ib("plb");
    String ca = promoCodeOf(a);
    String cb = promoCodeOf(b);

    String e1 = uniqueEmail("viatwo");
    click(ca);
    Cookie last = click(cb);
    register(e1, last);
    assertThat(((Number) row(e1).get("parent_ib_id")).longValue()).as("最后一次点的是 B").isEqualTo(b.customerId());

    String e2 = uniqueEmail("viatwobad");
    Cookie first = click(ca);
    assertThat(click("IB00000000")).as("无效码不写 Cookie").isNull();
    register(e2, first);
    assertThat(((Number) row(e2).get("parent_ib_id")).longValue()).as("后点的无效，仍归 A").isEqualTo(a.customerId());

    String e3 = uniqueEmail("viatyped");
    Cookie viaA = click(ca);
    postJson("/api/portal/auth/code", Map.of("email", e3, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    Map<String, Object> m = new HashMap<>();
    m.put("email", e3);
    m.put("code", codeSentTo(e3));
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "手填");
    m.put("terms", true);
    m.put("risk", true);
    m.put("promoCode", cb);
    postJson("/api/portal/auth/register", m, viaA).andExpect(status().isOk());
    assertThat(((Number) row(e3).get("parent_ib_id")).longValue()).as("手填 B 的码，优先于 A 的链接").isEqualTo(b.customerId());
    assertThat(row(e3).get("ref_source")).isEqualTo("PROMO_CODE");
  }
}
