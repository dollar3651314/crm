package app.crm.portal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.ib.api.PromoCodes;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * crm-proto-gap-2 新 13（Amos 2026-12-30："不应该提示给客户，而是在后台标注出来就好"）：注册时手填的推广码无效——
 * 客户这边照常注册、回应和填了有效码 / 没填一模一样（不能拿注册去试哪些码有效）；库里记下填的原文和原因
 * （BAD_FORMAT 格式不对：全角、中间有空格、太长；NOT_FOUND 没有这个码；IB_DISABLED IB 停用 / 被禁用），来源照"没填"算；
 * 有链接 Cookie 时归属照链接、无效码照样记。类结束按 {@code TestRows} 删干净。
 */
class PortalBadPromoTest extends PortalTestSupport {
  @Autowired
  PromoCodes promos;

  static app.crm.arch.LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = app.crm.arch.TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    app.crm.arch.TestRows.deleteSince(marks);
  }

  record Ib(long customerId, String code) {}

  Ib ib(String prefix) {
    long id = seedVerifiedCustomer(uniqueEmail(prefix), PASSWORD, "TH", LocalDateTime.parse("2026-01-01T00:00:00"));
    jdbc.update("INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (?, NULL, 1, NULL, 'ACTIVE',"
        + " UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", id);
    long node = jdbc.queryForObject("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, id);
    return new Ib(id, promos.codeFor(node));
  }

  /** 注册一位（手填推广码 promoCode，可空；可带链接 Cookie），返回回应 */
  JsonNode register(String email, String promoCode, Cookie... cookies) throws Exception {
    postJson("/api/portal/auth/code", Map.of("email", email, "purpose", "register", "country", "TH")).andExpect(status().isOk());
    Map<String, Object> m = new HashMap<>();
    m.put("email", email);
    m.put("code", codeSentTo(email));
    m.put("password", PASSWORD);
    m.put("country", "TH");
    m.put("name", "张三");
    m.put("terms", true);
    m.put("risk", true);
    if (promoCode != null) m.put("promoCode", promoCode);
    return body(postJson("/api/portal/auth/register", m, cookies).andExpect(status().isOk()));
  }

  Map<String, Object> row(String email) {
    // parent_ib_id 是 BIGINT UNSIGNED，驱动回 BigInteger；转成 Long 好比
    return jdbc.queryForMap("SELECT ref_source, CAST(parent_ib_id AS SIGNED) AS parent_ib_id, promo_code, bad_promo_code, bad_promo_reason FROM customer WHERE email_lc = ?", email.toLowerCase());
  }

  /** 回应的形状：所有键（递归，数组按第一个元素），值不比（客户号、邮箱每人不同） */
  static Set<String> shape(JsonNode n, String path, Set<String> out) {
    if (n.isObject()) {
      for (String k : n.propertyNames()) {
        out.add(path + "." + k);
        shape(n.get(k), path + "." + k, out);
      }
    } else if (n.isArray() && !n.isEmpty()) {
      shape(n.get(0), path + "[]", out);
    }
    return out;
  }

  /** 不存在的码（格式对）：随机生成到库里没有为止 */
  String unknownCode() {
    for (int i = 0; i < 50; i++) {
      String c = String.format("IB%08X", java.util.concurrent.ThreadLocalRandom.current().nextLong(1L << 32));
      if (jdbc.queryForObject("SELECT COUNT(*) FROM ib_node WHERE promo_code = ?", Integer.class, c) == 0) return c;
    }
    throw new IllegalStateException("找不到没用过的推广码");
  }

  /** 半角字母、数字换成全角（ＩＢ１２…） */
  static String fullWidth(String s) {
    StringBuilder b = new StringBuilder();
    for (char ch : s.toCharArray()) b.append(ch >= '!' && ch <= '~' ? (char) (ch - '!' + '！') : ch);
    return b.toString();
  }

  @Test
  @DisplayName("新 13 没有这个码 / 格式对的有效码 / 没填：三种注册回应的形状一模一样、都不提推广码；无效码记原文和 NOT_FOUND、来源自然流量、没有上级；有效码、没填不记")
  void notFoundLooksSame() throws Exception {
    Ib ib = ib("bp-ib");
    String unknown = unknownCode();
    String eBad = uniqueEmail("bp-nf");
    String eOk = uniqueEmail("bp-ok");
    String eNone = uniqueEmail("bp-none");
    JsonNode bad = register(eBad, "  " + unknown.toLowerCase() + " ");
    JsonNode ok = register(eOk, " " + ib.code().toLowerCase() + " ");
    JsonNode none = register(eNone, null);

    Set<String> sBad = shape(bad, "", new TreeSet<>());
    assertThat(sBad).as("无效码和有效码回应同一个形状（不能拿注册试码）").isEqualTo(shape(ok, "", new TreeSet<>())).isEqualTo(shape(none, "", new TreeSet<>()));
    for (JsonNode n : new JsonNode[] {bad, ok, none}) {
      String s = n.toString().toLowerCase();
      assertThat(s).doesNotContain("promo").doesNotContain("bad_").doesNotContain("not_found").doesNotContain(unknown.toLowerCase());
    }

    Map<String, Object> rb = row(eBad);
    assertThat(rb.get("bad_promo_reason")).isEqualTo(PromoCodes.NOT_FOUND);
    assertThat(rb.get("bad_promo_code")).as("记去首尾空白的原文（不转大写）").isEqualTo(unknown.toLowerCase());
    assertThat(rb.get("ref_source")).isEqualTo("NATURAL");
    assertThat(rb.get("parent_ib_id")).isNull();
    assertThat(rb.get("promo_code")).isNull();

    Map<String, Object> ro = row(eOk);
    assertThat(ro.get("ref_source")).isEqualTo("PROMO_CODE");
    assertThat(ro.get("parent_ib_id")).isEqualTo(ib.customerId());
    assertThat(ro.get("bad_promo_code")).isNull();
    assertThat(ro.get("bad_promo_reason")).isNull();
    Map<String, Object> rn = row(eNone);
    assertThat(rn.get("bad_promo_code")).isNull();
    assertThat(rn.get("bad_promo_reason")).isNull();
  }

  @Test
  @DisplayName("新 13 格式不对：有效码写成全角、中间加空格 → BAD_FORMAT，不当成那个 IB 的码（来源自然流量、没有上级）；超过 64 字的按字符截到 64（不切半个表情）")
  void badFormat() throws Exception {
    Ib ib = ib("bp-ib2");
    String eFull = uniqueEmail("bp-fw");
    String eSpace = uniqueEmail("bp-sp");
    String eLong = uniqueEmail("bp-long");
    register(eFull, fullWidth(ib.code()));
    String spaced = ib.code().substring(0, 4) + " " + ib.code().substring(4);
    register(eSpace, spaced);
    String longCode = "😀".repeat(70);
    register(eLong, longCode);

    Map<String, Object> f = row(eFull);
    assertThat(f.get("bad_promo_reason")).isEqualTo(PromoCodes.BAD_FORMAT);
    assertThat(f.get("bad_promo_code")).isEqualTo(fullWidth(ib.code()));
    assertThat(f.get("parent_ib_id")).isNull();
    assertThat(f.get("ref_source")).isEqualTo("NATURAL");
    Map<String, Object> s = row(eSpace);
    assertThat(s.get("bad_promo_reason")).isEqualTo(PromoCodes.BAD_FORMAT);
    assertThat(s.get("bad_promo_code")).isEqualTo(spaced);
    assertThat(s.get("parent_ib_id")).isNull();
    Map<String, Object> l = row(eLong);
    assertThat(l.get("bad_promo_reason")).isEqualTo(PromoCodes.BAD_FORMAT);
    assertThat((String) l.get("bad_promo_code")).isEqualTo("😀".repeat(64));
  }

  @Test
  @DisplayName("新 13 IB 停用 / IB 的客户被禁用：IB_DISABLED；手填无效码、带有效链接 Cookie：归属照链接（推广链接、上级是链接的 IB），无效码照样记")
  void disabledAndLink() throws Exception {
    Ib off = ib("bp-off");
    Ib banned = ib("bp-ban");
    Ib link = ib("bp-link");
    jdbc.update("UPDATE ib_node SET status = 'SUSPENDED' WHERE customer_id = ?", off.customerId());
    jdbc.update("UPDATE customer SET status = 'DISABLED' WHERE id = ?", banned.customerId());
    assertThat(promos.whyInvalid(off.code())).contains(PromoCodes.IB_DISABLED);
    assertThat(promos.whyInvalid(banned.code())).contains(PromoCodes.IB_DISABLED);
    assertThat(promos.whyInvalid(link.code())).isEmpty();
    assertThat(promos.whyInvalid("   ")).as("只有空白 = 没填").isEmpty();
    assertThat(promos.whyInvalid(null)).isEmpty();

    String eBan = uniqueEmail("bp-banned");
    register(eBan, banned.code());
    assertThat(row(eBan).get("bad_promo_reason")).isEqualTo(PromoCodes.IB_DISABLED);
    assertThat(row(eBan).get("parent_ib_id")).isNull();

    Cookie c = new Cookie("crm_promo", promos.remember(link.code(), PORTAL_IP).orElseThrow());
    String eLink = uniqueEmail("bp-vialink");
    register(eLink, off.code(), c);
    Map<String, Object> r = row(eLink);
    assertThat(r.get("ref_source")).as("手填的码无效 → 照链接").isEqualTo("PROMO_LINK");
    assertThat(r.get("parent_ib_id")).isEqualTo(link.customerId());
    assertThat(r.get("bad_promo_code")).isEqualTo(off.code());
    assertThat(r.get("bad_promo_reason")).isEqualTo(PromoCodes.IB_DISABLED);
  }
}
