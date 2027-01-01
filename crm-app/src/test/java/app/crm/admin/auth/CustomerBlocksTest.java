package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import app.crm.common.audit.Audit;
import app.crm.customer.api.Customers;
import app.crm.kyc.api.Kyc;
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
  @Autowired Kyc kyc;

  final List<Long> fundTx = new ArrayList<>();
  final List<Long> loginLogs = new ArrayList<>();
  final List<Long> kycApps = new ArrayList<>();
  final List<Long> approvals = new ArrayList<>();
  final List<Long> noticeOf = new ArrayList<>();
  /**
   * 撞号用例里"库里没有这个号的认证单"时现造的客户 A：用完删掉。造不造看库里前面的类留下了什么（id 撞没撞上），
   * 不删的话这个类留下的客户数随跑的先后在 8、9 之间变（crm-proto-gap-2 PR-B CI：前面多了一个类，留了 9 行超名单）
   */
  final List<Long> ownCustomers = new ArrayList<>();

  @AfterEach
  void cleanOwn() {
    for (Long id : fundTx) jdbc.update("DELETE FROM fund_tx WHERE id = ?", id);
    for (Long id : loginLogs) jdbc.update("DELETE FROM customer_login_log WHERE id = ?", id);
    for (Long id : kycApps) jdbc.update("DELETE FROM kyc_application WHERE id = ?", id);
    for (Long id : approvals) jdbc.update("DELETE FROM approval WHERE id = ?", id);
    for (Long id : noticeOf) jdbc.update("DELETE FROM customer_notice WHERE customer_id = ? AND event = 'E-07'", id);
    for (Long id : ownCustomers) jdbc.update("DELETE FROM customer WHERE id = ?", id);
    ownCustomers.clear();
  }

  long customer(Long salesId) {
    String email = "cb-" + System.nanoTime() + "@example.test";
    long id = customers.create(new Customers.NewCustomer(email, email, "$2a$10$abcdefghijklmnopqrstuv", "TH", "Budi", null, null, "自然流量", null,
        "127.0.0.1", LocalDateTime.of(2026, 12, 1, 3, 0)));
    jdbc.update("UPDATE customer SET status = 'ACTIVE', sales_id = ? WHERE id = ?", salesId, id);
    return id;
  }

  void login(long cid, LocalDateTime at, boolean ok, String reason, String ip) {
    jdbc.update("INSERT INTO customer_login_log (email_lc, customer_id, ip, device, ok, reason, at_utc) VALUES (?, ?, ?, ?, ?, ?, ?)", "cb@example.test", cid, ip,
        ok ? "Chrome / Windows" : null, ok, reason, Timestamp.valueOf(at));
    loginLogs.add(jdbc.queryForObject("SELECT MAX(id) FROM customer_login_log WHERE customer_id = ?", Long.class, cid));
  }

  long fund(long cid, String no, LocalDateTime at) {
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, created_at, updated_at) VALUES (?, 'WITHDRAW', 'DONE', ?, ?, 'MAIN', ?, ?)",
        no, cid, new BigDecimal("12.34"), Timestamp.valueOf(at), Timestamp.valueOf(at));
    long id = jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
    fundTx.add(id);
    return id;
  }

  LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC).withNano(0); // 应用的钟（测试里可拨）
  }

  /** 插一张认证单；id 不为空时用指定的 id（造"认证单号 = 别的客户号"） */
  long kycApp(Long id, long cid, String status) {
    int version = jdbc.queryForObject("SELECT COALESCE(MAX(version_no), 0) + 1 FROM kyc_application WHERE customer_id = ?", Integer.class, cid);
    jdbc.update("INSERT INTO kyc_application (id, customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, submitted_at)"
        + " VALUES (?, ?, ?, ?, 'ID_CARD', ?, ?, '1234', ?)", id, cid, version, status, new byte[] {1}, "0".repeat(64), Timestamp.valueOf(now()));
    long got = id != null ? id : jdbc.queryForObject("SELECT MAX(id) FROM kyc_application WHERE customer_id = ?", Long.class, cid);
    kycApps.add(got);
    return got;
  }

  /** 操作记录一页：来源|动作|对象类型|经办人 */
  List<String> rows(JsonNode page) {
    List<String> got = new ArrayList<>();
    for (JsonNode it : page.get("items"))
      got.add(it.get("source").asString() + "|" + it.path("action").asString() + "|" + it.get("objectType").asString() + "|" + it.path("actorName").asString());
    return got;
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
    assertThat(first.has("country") && first.get("country").isNull()).as("国家 / 地区没存，回 null（Amos 01-01 定：接了 CDN 再用）").isTrue();
    // crm-batch-b#1：设备照库里记的回；没记的（旧记录）回 null
    assertThat(first.get("device").isNull()).isTrue();
    assertThat(p1.get("items").get(1).get("device").asString()).isEqualTo("Chrome / Windows");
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
    // 别的客户的资金单和资金单审计（#133 审查 M7 / M10：资金流水、资金单审计都要按客户过滤）
    String otherNo = "CBO" + System.nanoTime();
    long otherTx = fund(other, otherNo, now.minusMinutes(10));
    audit.writeAlone(new Audit.Entry(Audit.Actor.staff(cs.id(), "客服C"), "资金", "fund_tx", String.valueOf(otherTx), "资金单标失败", null, null, null, OFFICE_IP, null, true));

    JsonNode a = getOk("/api/admin/customers/" + c + "/activity?size=20", cs);
    List<String> got = new ArrayList<>();
    for (JsonNode it : a.get("items")) got.add(it.get("source").asString() + "|" + it.path("action").asString() + "|" + it.get("objectType").asString());
    assertThat(got).as("审计两条（客户本人、他的资金单）+ 资金流水一条").contains("AUDIT|打标签|customer", "AUDIT|资金单标完成|fund_tx", "FUND||fund_tx");
    assertThat(got).as("别的客户的审计不混进来").doesNotContain("AUDIT|改资料|customer");
    assertThat(got).as("别的客户的资金单审计不混进来").doesNotContain("AUDIT|资金单标失败|fund_tx");
    assertThat(a.toString()).as("别的客户的资金流水不混进来").doesNotContain(otherNo);
    assertThat(a.get("total").asLong()).as("只有这位客户的 3 条").isEqualTo(3);
    JsonNode fundRow = null;
    for (JsonNode it : a.get("items")) if ("FUND".equals(it.get("source").asString())) fundRow = it;
    assertThat(fundRow.get("txNo").asString()).isEqualTo(no);
    assertThat(fundRow.get("amount").decimalValue()).isEqualByComparingTo("12.34");
    // crm-regression-fix-b#1 第 17 项：带经办人类型（页面按类型翻"系统 · 定时器"）；资金流水那半是 null
    assertThat(fundRow.get("actorType").isNull()).isTrue();
    for (JsonNode it : a.get("items")) if ("AUDIT".equals(it.get("source").asString())) assertThat(it.get("actorType").asString()).isEqualTo("STAFF");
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
    // 越权访问不列进被访问客户的操作记录（Amos 12-22 确认）
    JsonNode t = getOk("/api/admin/customers/" + theirs + "/activity?size=20", who("sa", "超管SA"));
    assertThat(t.toString()).as("越权访问不算对这位客户做了什么").doesNotContain("越权访问");
  }

  @Test
  @DisplayName("#133 🔴1 撞号：撤销认证的审计对象号是客户号——认证单号撞上 B 的客户号时，B 的撤销认证只在 B 的档案里，不出现在认证单主人 A 的档案里")
  void 撤销认证不串号() throws Exception {
    Who sa = who("sa", "超管SA");
    long b = customer(null);
    // A：认证单号正好等于 B 的客户号的那位客户（库里已经有这个号的单就用它的主人，没有就造一位、插一张指定号的单）
    List<Long> owner = jdbc.queryForList("SELECT customer_id FROM kyc_application WHERE id = ?", Long.class, b);
    long a;
    if (owner.isEmpty()) {
      a = customer(null);
      ownCustomers.add(a);
      kycApp(b, a, "SUBMITTED");
    } else {
      a = owner.get(0);
    }
    assertThat(a).as("撞号的认证单是别的客户的").isNotEqualTo(b);
    long bApp = kycApp(null, b, "APPROVED");
    assertThat(bApp).as("B 自己的认证单号不等于 B 的客户号").isNotEqualTo(b);
    String staffName = "撤销员" + System.nanoTime() % 1_000_000;
    noticeOf.add(b);
    kyc.revoke(b, "撞号用例", sa.id(), staffName, OFFICE_IP);

    assertThat(rows(getOk("/api/admin/customers/" + b + "/activity?size=20", sa)))
        .as("B 自己看得到撤销认证和经办人").contains("AUDIT|撤销认证|kyc_application|" + staffName);
    assertThat(getOk("/api/admin/customers/" + a + "/activity?size=50", sa).toString()).as("A 的档案里没有 B 的撤销认证").doesNotContain(staffName);
  }

  @Test
  @DisplayName("#133 M5b 操作记录翻页：两种来源 26 条、同一时刻交错，20 条一页翻完不重不漏、按 (时刻, sid) 倒序")
  void 操作记录翻页() throws Exception {
    Who cs = who("cs", "客服C");
    long c = customer(null);
    String tag = "翻页" + System.nanoTime() % 1_000_000 + "-";
    for (int i = 0; i < 13; i++) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(cs.id(), "客服C"), "客户资料", "customer", String.valueOf(c), tag + i, null, null, null, OFFICE_IP, null, false));
    }
    // 资金单的建单时刻取审计的时刻：两种来源同一时刻交错
    List<Timestamp> ats = jdbc.queryForList("SELECT at_utc FROM audit_log WHERE object_type = 'customer' AND object_id = ? AND action LIKE ? ORDER BY id", Timestamp.class,
        String.valueOf(c), tag + "%");
    assertThat(ats).hasSize(13);
    List<String> want = new ArrayList<>();
    for (int i = 0; i < 13; i++) {
      String no = "CBP" + System.nanoTime();
      fund(c, no, ats.get(i).toLocalDateTime());
      want.add("FUND|" + no);
      want.add("AUDIT|" + tag + i);
    }
    List<String> seen = new ArrayList<>();
    List<String> order = new ArrayList<>();
    String after = null;
    for (int page = 0; page < 5; page++) {
      JsonNode p = getOk("/api/admin/customers/" + c + "/activity?size=20" + (after == null ? "" : "&after=" + after), cs);
      assertThat(p.get("total").asLong()).isEqualTo(26);
      for (JsonNode it : p.get("items")) {
        seen.add("FUND".equals(it.get("source").asString()) ? "FUND|" + it.get("txNo").asString() : "AUDIT|" + it.get("action").asString());
        order.add(it.get("at").asString());
      }
      after = p.get("next").isNull() ? null : p.get("next").asString();
      if (after == null) break;
    }
    assertThat(seen).as("翻完不重不漏").hasSize(26).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(want);
    List<String> sorted = new ArrayList<>(order);
    sorted.sort(java.util.Comparator.reverseOrder());
    assertThat(order).as("按时刻倒序").isEqualTo(sorted);
  }

  @Test
  @DisplayName("#133 KYC 审批单归 KH-05：运营、财务（有 KH-09、没有 KH-05）看不到这位客户的 KYC 审批单记录，别的审批单照看；超管看得到")
  void KYC审批单只给KH05() throws Exception {
    long c = customer(null);
    Who sa = who("sa", "超管SA");
    String tag = "K" + System.nanoTime() % 1_000_000;
    for (String type : List.of("KYC", "MT_LEV")) {
      jdbc.update("INSERT INTO approval (approval_no, type, ref_id, summary, initiator_type, initiator_id, initiator_name, status, deadline_at_utc, created_at)"
          + " VALUES (?, ?, ?, ?, 'CUSTOMER', ?, 'Budi', 'PENDING', ?, ?)", "APR-" + tag + type.charAt(0), type, tag, type + tag, c, Timestamp.valueOf(now().plusDays(1)),
          Timestamp.valueOf(now()));
      long id = jdbc.queryForObject("SELECT id FROM approval WHERE approval_no = ?", Long.class, "APR-" + tag + type.charAt(0));
      approvals.add(id);
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(sa.id(), "审核员" + tag), "审批", "approval", String.valueOf(id), "领取" + type, null, null, null, OFFICE_IP, null, false));
    }
    assertThat(rows(getOk("/api/admin/customers/" + c + "/activity?size=20", sa))).as("超管两张都看得到")
        .contains("AUDIT|领取KYC|approval|审核员" + tag, "AUDIT|领取MT_LEV|approval|审核员" + tag);
    for (String role : List.of("op", "fn")) {
      Who w = who(role, "档案" + role);
      assertThat(has(w, "KH-09")).as(role + " 有 KH-09").isTrue();
      assertThat(has(w, "KH-05")).as(role + " 没有 KH-05").isFalse();
      List<String> got = rows(getOk("/api/admin/customers/" + c + "/activity?size=20", w));
      assertThat(got).as(role + " 看不到 KYC 审批单（审核人、审核结果归 KH-05）").doesNotContain("AUDIT|领取KYC|approval|审核员" + tag);
      assertThat(got).as(role + " 别的审批单照看").contains("AUDIT|领取MT_LEV|approval|审核员" + tag);
    }
  }
}
