package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/**
 * B6-12 资金流水越权修复（#124 审查 🔴1：客服 cs、销售 sl 有 KH-17 没有 ZJ-01，直接输网址调出金、划转列表过了权限检查）。
 *
 * <p>主流程：资金管理页的出金、划转列表和详情守 ZJ-01"看资金流水"；出金详情另给 SP-05（审批中心看出金单）。
 * 7 个预置角色逐个真登录，<b>两个方向都核</b>：有 ZJ-01 的过权限检查，没有的 403 FORBIDDEN 并记一条"越权访问"（断言真被拒，不只看"不是 200"）。
 * 是不是有 ZJ-01 取自本人的 {@code /api/admin/me}，不在用例里写死哪个角色有。
 * 详情用一个不存在的单号：过了权限检查的是 404（单不存在），没过的是 403——只核权限检查本身，不用造单。
 */
class FundListPermTest extends ApprovalTestSupport {
  static final List<String> PRESETS = List.of("sa", "cs", "op", "fn", "rk", "sl", "slm");
  static final long NO_SUCH = 987_654_321_012L;

  /**
   * 本类造的客户、员工、出金单类结束时删掉（arch/LeftoverRowsGuard，问题索引"往共用表插数据的用例没删干净"第 4 次：#131 加这个类时没删，
   * "出金详情范围参数不绑反"为了凑 id 对齐循环建单，一次留下两百多张待审批出金单，会被别的类的全局任务捡走）。删完核对本类一行不留。
   */
  static LeftoverRowsGuard.Marks marks;

  @BeforeAll
  static void markRows() {
    marks = TestRows.mark();
  }

  @AfterAll
  static void deleteRows() {
    LeftoverRowsGuard.Leftover left = TestRows.deleteSince(marks);
    if (left != null) {
      assertThat(left.counts().values()).as("清理后本类在 customer、staff、fund_tx 一行不留").allMatch(n -> n == 0);
      assertThat(left.activeFundTx()).isEmpty();
    }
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

  /** 这个接口这个人该过就过（200 或 404），该拒就 403 FORBIDDEN 并多一条"越权访问"；返回不符合的说明 */
  String check(Who w, String role, String path, boolean allowed, int okStatus) throws Exception {
    long before = denials(w);
    MockHttpServletResponse r = raw(path, w);
    if (allowed) {
      return r.getStatus() == okStatus ? null : role + " " + path + "：该放行（" + okStatus + "），实际 " + r.getStatus() + " " + r.getContentAsString();
    }
    if (r.getStatus() != 403) return role + " " + path + "：该拒（403），实际 " + r.getStatus();
    JsonNode b = JSON.readTree(r.getContentAsString());
    if (!"FORBIDDEN".equals(b.path("code").asString())) return role + " " + path + "：错误码不是 FORBIDDEN：" + r.getContentAsString();
    if (b.has("items")) return role + " " + path + "：403 还带了列表";
    if (denials(w) != before + 1) return role + " " + path + "：没记\"越权访问\"";
    return null;
  }

  @Test
  @DisplayName("B6-12 主流程：7 个预置角色真登录调出金、划转、全部流水列表和详情——有 ZJ-01 的放行，没有的（客服、运营、销售、销售主管）403 并记越权访问；"
      + "出金详情有 SP-05 也放行")
  void 预置角色两个方向() throws Exception {
    List<String> bad = new ArrayList<>();
    List<String> allowedRoles = new ArrayList<>();
    for (String role : PRESETS) {
      Who w = who(role, "资金" + role);
      boolean zj01 = has(w, "ZJ-01");
      boolean sp05 = has(w, "SP-05");
      if (zj01) allowedRoles.add(role);
      // crm-funds-list#1：全部流水 / 入金（/api/admin/funds/ledger）同样守 ZJ-01
      for (String p : List.of("/api/admin/funds/withdrawals?size=20", "/api/admin/funds/transfers?size=20", "/api/admin/funds/ledger?size=20")) {
        String e = check(w, role, p, zj01, 200);
        if (e != null) bad.add(e);
      }
      String e = check(w, role, "/api/admin/funds/transfers/" + NO_SUCH, zj01, 404);
      if (e != null) bad.add(e);
      e = check(w, role, "/api/admin/funds/ledger/" + NO_SUCH, zj01, 404);
      if (e != null) bad.add(e);
      e = check(w, role, "/api/admin/funds/withdrawals/" + NO_SUCH, zj01 || sp05, 404);
      if (e != null) bad.add(e);
    }
    assertThat(bad).as("预置角色调资金流水接口，按 ZJ-01（出金详情另认 SP-05）放行").isEmpty();
    // 钉住这次的口子：客服、销售有 KH-17、没有 ZJ-01，必须在被拒的一边
    Who cs = who("cs", "客服C");
    Who sl = who("sl", "销售S");
    assertThat(has(cs, "KH-17") && !has(cs, "ZJ-01")).as("客服有 KH-17 没有 ZJ-01（反方向的典型）").isTrue();
    assertThat(has(sl, "KH-17") && !has(sl, "ZJ-01")).as("销售有 KH-17 没有 ZJ-01").isTrue();
    assertThat(allowedRoles).as("放行的预置角色").containsExactlyInAnyOrder("sa", "fn", "rk");
  }

  @Test
  @DisplayName("B6-12：自建角色只有 SP-05（出金审批）——审批中心看出金单详情放行，出金、划转列表照样 403；只有 KH-17 的自建角色列表、详情都 403")
  void 自建角色() throws Exception {
    Who sp05 = inRole(List.of("SP-01", "SP-05"));
    assertThat(check(sp05, "SP-05", "/api/admin/funds/withdrawals/" + NO_SUCH, true, 404)).isNull();
    assertThat(check(sp05, "SP-05", "/api/admin/funds/withdrawals?size=20", false, 0)).isNull();
    assertThat(check(sp05, "SP-05", "/api/admin/funds/transfers/" + NO_SUCH, false, 0)).isNull();
    Who kh17 = inRole(List.of("KH-01", "KH-17"));
    for (String p : List.of("/api/admin/funds/withdrawals?size=20", "/api/admin/funds/transfers?size=20",
        "/api/admin/funds/withdrawals/" + NO_SUCH, "/api/admin/funds/transfers/" + NO_SUCH)) {
      assertThat(check(kh17, "KH-17", p, false, 0)).isNull();
    }
  }

  // ------------------------------------------------------------------ 出金详情的数据范围参数绑反（main 热修，移植 staging #122 的修复）

  long seq;

  long rawCustomer(Long salesId) {
    String no = "H" + System.nanoTime() % 1_000_000_000L + (++seq);
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, email, email, no, salesId);
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  long rawWithdrawal(long customerId) {
    String no = "WDR-H" + System.nanoTime() % 1_000_000_000L + (++seq);
    jdbc.update("INSERT INTO fund_tx (tx_no, type, status, customer_id, amount, wallet_kind, to_chain, to_address, created_at, updated_at)"
        + " VALUES (?, 'WITHDRAW', 'PENDING', ?, 100.00, 'MAIN', 'TRC20', 'TXYZabcdefghijklmnopqrstuvwxyz1234', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", no, customerId);
    return jdbc.queryForObject("SELECT id FROM fund_tx WHERE tx_no = ?", Long.class, no);
  }

  /** 自建角色：只有 ZJ-01、范围"名下" */
  long ownScopeRole() throws Exception {
    Who sa = who("sa", "超管SA");
    return body(post("/api/admin/roles", sa, Map.of("name", "名下资金" + System.nanoTime() % 1_000_000, "dataScope", "OWN", "perms", List.of("ZJ-01"),
        "reason", "测试", "confirm", true)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())).get("id").asLong();
  }

  /** 指定 id 的员工（造"员工 id = 出金单 id"的对齐情况）；调用前要先确认这个 id 没被占 */
  Who staffWithId(long id, long role) throws Exception {
    String email = "own" + id + "x" + System.nanoTime() % 100_000 + "@example.test";
    jdbc.update("INSERT INTO staff (id, email, email_lc, name, role_id, status, password_hash, created_at) VALUES (?,?,?,?,?, 'ACTIVE', ?, UTC_TIMESTAMP(3))",
        id, email, email, "名下资金员工", role, Passwords.hash(PASSWORD));
    byte[] secret = Totp.newSecret();
    jdbc.update("UPDATE staff SET totp_secret_enc = ? WHERE id = ?", cipher.encrypt(id, secret), id);
    Staff t = new Staff(id, email, secret, "名下资金员工");
    return new Who(t, login(t, OFFICE_IP));
  }

  @Test
  @DisplayName("出金详情数据范围（main 热修，移植 #122）：名下范围的员工，员工 id 恰好等于某张出金单 id、那张单客户的销售 id 又等于范围外目标单 id 时——"
      + "范围外的单必须 404、不带单号；名下客户的单照常 200（参数绑反时这两条都错）")
  void 出金详情范围参数不绑反() throws Exception {
    Staff other = staff("sl", "别的销售");
    long role = ownScopeRole();                                       // 先把要建的员工都建好，下面挑的 id 不会再被占
    long target;                                                      // 范围外的目标单 T（别的销售的客户）；它的 id 当员工 id 要没被占
    do {
      target = rawWithdrawal(rawCustomer(other.id()));
    } while (count("SELECT COUNT(*) FROM staff WHERE id = ?", target) > 0);
    staffWithId(target, roleId("sl"));                                // 销售 Y：员工 id = T 的单号 id（customer.sales_id 有外键，要真有这个员工）
    long bridge;                                                      // W2：客户的销售是 Y（销售 id = T 的单号 id）
    do {
      bridge = rawWithdrawal(rawCustomer(target));
    } while (count("SELECT COUNT(*) FROM staff WHERE id = ?", bridge) > 0);
    Who viewer = staffWithId(bridge, role);                           // 看的人：员工 id = W2 的单号 id
    assertThat(viewer.id()).isEqualTo(bridge);
    String targetNo = jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, target);

    long audits = count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", viewer.id());
    MockHttpServletResponse r = raw("/api/admin/funds/withdrawals/" + target, viewer);
    assertThat(r.getStatus()).as("范围外的出金单按不存在 404").isEqualTo(404);
    assertThat(r.getContentAsString()).doesNotContain(targetNo);
    // staging 上范围外但存在的单和不存在一样 404，另记一条"越权访问"（AC-31-02，和客户、划转同一口径；main 热修版没有这条，回合时按 staging 改）
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", viewer.id())).as("只多一条越权访问，别的审计不写").isEqualTo(audits + 1);
    assertThat(count("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问' AND object_type = 'fund_tx' AND object_id = ?",
        viewer.id(), String.valueOf(target))).as("越权访问记在目标单上").isEqualTo(1);

    long mine = rawWithdrawal(rawCustomer(viewer.id()));
    MockHttpServletResponse ok = raw("/api/admin/funds/withdrawals/" + mine, viewer);
    assertThat(ok.getStatus()).as("名下客户的出金单能看").isEqualTo(200);
    assertThat(ok.getContentAsString()).contains(jdbc.queryForObject("SELECT tx_no FROM fund_tx WHERE id = ?", String.class, mine));
  }

  Who inRole(List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "资金" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "自建资金员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }
}
