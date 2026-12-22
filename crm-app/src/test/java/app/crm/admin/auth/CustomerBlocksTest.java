package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import app.crm.common.audit.Audit;
import app.crm.customer.api.Customers;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import tools.jackson.databind.JsonNode;

/**
 * B6-11a 客户档案"登录记录"（KH-08）、"操作记录"（KH-09）两块（流程 20 客户档案；原型 内部后台.html 第 1399、1403 行）。
 * 主流程：客服打开客户档案 → 看到这位客户的门户登录记录（最近 180 天，新的在前，能往后翻）和操作记录（审计 + 资金流水，新的在前）。
 * 权限两个方向都核（沿用 FundListPermTest 写法）：7 个预置角色真登录，有该权限点（取自本人 /me）的放行，没有的 403 FORBIDDEN 并记越权访问；
 * 数据范围：只能看范围内的客户，范围外 404 并记越权访问。
 */
class CustomerBlocksTest extends ApprovalTestSupport {
  static final List<String> PRESETS = List.of("sa", "cs", "op", "fn", "rk", "sl", "slm");

  @Autowired Customers customers;
  @Autowired Audit audit;

  final List<Long> fundTx = new ArrayList<>();
  final List<Long> loginLogs = new ArrayList<>();

  @AfterEach
  void cleanOwn() {
    for (Long id : fundTx) jdbc.update("DELETE FROM fund_tx WHERE id = ?", id);
    for (Long id : loginLogs) jdbc.update("DELETE FROM customer_login_log WHERE id = ?", id);
  }

  long customer(Long salesId) {
    String email = "cb-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", salesId, id);
    return id;
  }

  void login(long cid, LocalDateTime at, boolean ok, String reason, String ip) {
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, ok, reason, at_utc) VALUES (?, ?, ?, ?, ?, ?)", "cb@example.test", cid, ip, ok, reason,
        Timestamp.valueOf(at));
    loginLogs.add(jdbc.queryForObject("SELECT MAX(id) FROM customer_login_log WHERE customer_id = ?", Long.class, cid));
  }

  long fund(long cid, String no, LocalDateTime at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        no, cid, new BigDecimal("12.34"), Timestamp.valueOf(at), Timestamp.valueOf(at));
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
    fundTx.add(id);
    return id;
  }

  MockHttpServletResponse raw(String path, Who by) throws Exception {
    return mvc.perform(get(path).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(by.c())).andReturn().getResponse();
  }

  boolean has(Who w, String perm) throws Exception {
    for (JsonNode p : getOk("/api/admin/me", w).get("perms")) if (perm.equals(p.asString())) return true;
    return false;
  }

  long denials(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.id());
  }

  Who inRole(String scope, List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "档案" + System.nanoTime() % 1_000_000, "dataScope", scope, "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "档案员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }

  @Test
  @DisplayName("B6-11a 主流程：客服看登录记录（最近 180 天、新的在前、失败带原因、20 条一页能往后翻）和操作记录（这位客户的审计 + 资金流水，别的客户的不混进来）")
  void 客服看登录记录和操作记录() throws Exception {
    Who cs = who("cs", "客服C");
    long c = customer(null);
    long other = customer(null);
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC).withNano(0); // 应用的钟（测试里可拨）
    login(c, now.minusDays(181), true, null, "198.51.100.1"); // 超过 180 天，不回
    for (int i = 0; i < 21; i++) login(c, now.minusHours(21 - i), i != 20, i == 20 ? "WRONG_PASSWORD" : null, "203.0.113." + i);
    login(other, now.minusMinutes(5), true, null, "192.0.2.9");

    JsonNode p1 = getOk("/api/admin/customers/" + c + "/login-logs?size=20", cs);
    assertThat(p1.get("total").asLong()).as("180 天内 21 条").isEqualTo(21);
    assertThat(p1.get("items")).hasSize(20);
    JsonNode first = p1.get("items").get(0);
    assertThat(first.get("ip").asString()).as("新的在前").isEqualTo("203.0.113.20");
    assertThat(first.get("ok").asBoolean()).isFalse();
    assertThat(first.get("reason").asString()).isEqualTo("WRONG_PASSWORD");
    assertThat(first.has("country") && first.get("country").isNull()).as("国家 / 地区没存，回 null").isTrue();
    JsonNode p2 = getOk("/api/admin/customers/" + c + "/login-logs?size=20&after=" + p1.get("next").asString(), cs);
    assertThat(p2.get("items")).hasSize(1);
    assertThat(p2.get("items").get(0).get("ip").asString()).isEqualTo("203.0.113.0");
    assertThat(p2.get("next").isNull()).isTrue();
    assertThat(p1.toString() + p2).as("别的客户、180 天前的都不在").doesNotContain("192.0.2.9").doesNotContain("198.51.100.1");

    String no = "CBW" + System.nanoTime();
    long tx = fund(c, no, now.minusMinutes(30));
    audit.writeAlone(new Audit.Entry(Audit.Actor.staff(cs.id(), "客服C"), "客户资料", "customer", String.valueOf(c), "打标签", null, null, null, OFFICE_IP, null, false));
    audit.writeAlone(new Audit.Entry(Audit.Actor.staff(cs.id(), "客服C"), "资金", "fund_tx", String.valueOf(tx), "资金单标完成", null, null, null, OFFICE_IP, null, true));
    audit.writeAlone(new Audit.Entry(Audit.Actor.staff(cs.id(), "客服C"), "客户资料", "customer", String.valueOf(other), "改资料", null, null, null, OFFICE_IP, null, false));

    JsonNode a = getOk("/api/admin/customers/" + c + "/activity?size=20", cs);
    List<String> got = new ArrayList<>();
    for (JsonNode it : a.get("items")) got.add(it.get("source").asString() + "|" + it.path("action").asString() + "|" + it.get("objectType").asString());
    assertThat(got).as("审计两条（客户本人、他的资金单）+ 资金流水一条").contains("AUDIT|打标签|customer", "AUDIT|资金单标完成|fund_tx", "FUND||fund_tx");
    assertThat(got).as("别的客户的审计不混进来").doesNotContain("AUDIT|改资料|customer");
    JsonNode fundRow = null;
    for (JsonNode it : a.get("items")) if ("FUND".equals(it.get("source").asString())) fundRow = it;
    assertThat(fundRow.get("txNo").asString()).isEqualTo(no);
    assertThat(fundRow.get("amount").decimalValue()).isEqualByComparingTo("12.34");
    assertThat(a.get("items").get(a.get("items").size() - 1).get("source").asString()).as("按时间倒序：半小时前的资金单在最后").isEqualTo("FUND");
    assertThat(a.toString()).as("不回改前改后、IP、原因").doesNotContain(OFFICE_IP).doesNotContain("\"before\"");
  }

  @Test
  @DisplayName("B6-11a 两个方向：7 个预置角色真登录——有 KH-08 / KH-09 的放行，没有的 403 FORBIDDEN 并记越权访问")
  void 预置角色两个方向() throws Exception {
    long c = customer(null);
    List<String> bad = new ArrayList<>();
    Map<String, Who> by = new java.util.HashMap<>();
    for (String role : PRESETS) {
      Who w = who(role, "档案" + role); // 每个角色只登录一次（同一 IP 登录有频率限制）
      by.put(role, w);
      for (var e : Map.of("login-logs", "KH-08", "activity", "KH-09").entrySet()) {
        boolean allowed = has(w, e.getValue());
        long before = denials(w);
        MockHttpServletResponse r = raw("/api/admin/customers/" + c + "/" + e.getKey() + "?size=20", w);
        String where = role + " " + e.getKey();
        if (allowed) {
          // 销售、销售主管有的话也只能看范围内的；这位客户没有销售，范围不是全部的会 404
          boolean all = "ALL".equals(jdbc.queryForObject("SELECT data_scope FROM role WHERE code = ?", String.class, role)) || "sa".equals(role);
          if (r.getStatus() != (all ? 200 : 404)) bad.add(where + "：该放行，实际 " + r.getStatus());
        } else {
          if (r.getStatus() != 403) bad.add(where + "：该拒（403），实际 " + r.getStatus());
          else if (!"FORBIDDEN".equals(JSON.readTree(r.getContentAsString()).path("code").asString())) bad.add(where + "：错误码不是 FORBIDDEN");
          else if (r.getContentAsString().contains("items")) bad.add(where + "：403 还带了列表");
          else if (denials(w) != before + 1) bad.add(where + "：没记越权访问");
        }
      }
    }
    assertThat(bad).isEmpty();
    // 钉住说明书 31：KH-08 客服、风控；KH-09 客服、运营、风控、财务（超管全部）
    for (String role : List.of("cs", "rk")) assertThat(has(by.get(role), "KH-08")).as(role + " 有 KH-08").isTrue();
    for (String role : List.of("cs", "op", "rk", "fn")) assertThat(has(by.get(role), "KH-09")).as(role + " 有 KH-09").isTrue();
    assertThat(has(by.get("sl"), "KH-08")).as("销售看不到登录记录（36 MG-8）").isFalse();
  }

  @Test
  @DisplayName("B6-11a 数据范围：范围是名下的自建角色（KH-08、KH-09）看名下客户 200，看别人的客户两块都 404 并记越权访问，返回里没有对方的记录")
  void 数据范围() throws Exception {
    Who mine = inRole("OWN", List.of("KH-01", "KH-08", "KH-09"));
    long c = customer(mine.id());
    long theirs = customer(null);
    login(theirs, LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC).minusMinutes(3), true, null, "192.0.2.77");
    assertThat(raw("/api/admin/customers/" + c + "/login-logs?size=20", mine).getStatus()).isEqualTo(200);
    assertThat(raw("/api/admin/customers/" + c + "/activity?size=20", mine).getStatus()).isEqualTo(200);
    for (String block : List.of("login-logs", "activity")) {
      long before = denials(mine);
      MockHttpServletResponse r = raw("/api/admin/customers/" + theirs + "/" + block + "?size=20", mine);
      assertThat(r.getStatus()).as(block + " 范围外 404").isEqualTo(404);
      assertThat(r.getContentAsString()).doesNotContain("192.0.2.77");
      assertThat(denials(mine)).as(block + " 记越权访问").isEqualTo(before + 1);
    }
  }
}
