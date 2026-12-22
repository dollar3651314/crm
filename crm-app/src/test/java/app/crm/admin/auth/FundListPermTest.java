package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
  @DisplayName("B6-12 主流程：7 个预置角色真登录调出金、划转列表和详情——有 ZJ-01 的放行，没有的（客服、运营、销售、销售主管）403 并记越权访问；"
      + "出金详情有 SP-05 也放行")
  void 预置角色两个方向() throws Exception {
    List<String> bad = new ArrayList<>();
    List<String> allowedRoles = new ArrayList<>();
    for (String role : PRESETS) {
      Who w = who(role, "资金" + role);
      boolean zj01 = has(w, "ZJ-01");
      boolean sp05 = has(w, "SP-05");
      if (zj01) allowedRoles.add(role);
      for (String p : List.of("/api/admin/funds/withdrawals?size=20", "/api/admin/funds/transfers?size=20")) {
        String e = check(w, role, p, zj01, 200);
        if (e != null) bad.add(e);
      }
      String e = check(w, role, "/api/admin/funds/transfers/" + NO_SUCH, zj01, 404);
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

  Who inRole(List<String> perms) throws Exception {
    Who sa = who("sa", "超管SA");
    long role = body(post("/api/admin/roles", sa, Map.of("name", "资金" + System.nanoTime() % 1_000_000, "dataScope", "ALL", "perms", perms,
        "reason", "测试", "confirm", true)).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())).get("id").asLong();
    Staff t = staff("cs", "自建资金员工");
    jdbc.update("UPDATE staff SET role_id = ? WHERE id = ?", role, t.id());
    return new Who(t, login(t, OFFICE_IP));
  }
}
