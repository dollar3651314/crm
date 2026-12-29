package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 数据范围（第 1 批 D4-a1，R-31-02）：员工列表每行带角色上的数据范围、能按它筛；本人的数据范围每次请求从库里读进请求上下文（"我是谁"里能看到）。
 * 库里有别的用例留下的员工，按本用例建的员工号筛出来再精确断言。
 */
class StaffDataScopeTest extends AdminTestSupport {
  private int seq;

  /** 带给定数据范围的角色（data_scope 原样写库，可以是认不出的值） */
  String role(String scope) {
    String code = "ds_" + (++seq) + "_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?,?, 0, 'ACTIVE', UTC_TIMESTAMP(3))", code, code, scope);
    jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?, 'KH-01')", roleId(code));
    return code;
  }

  /** 员工列表；dataScope 为 null 时不带这个参数 */
  org.springframework.test.web.servlet.ResultActions staffGet(Cookie sa, String dataScope) throws Exception {
    var b = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/admin/staff").cookie(sa).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    });
    if (dataScope != null) b = b.param("dataScope", dataScope);
    return mvc.perform(b);
  }

  JsonNode staffList(Cookie sa, String dataScope) throws Exception {
    return body(staffGet(sa, dataScope).andExpect(status().isOk()));
  }

  /** 列表里本用例建的员工：员工号 → 数据范围 */
  static Map<Long, String> mine(JsonNode rows, List<Long> ids) {
    Map<Long, String> m = new HashMap<>();
    for (JsonNode r : rows) if (ids.contains(r.get("id").asLong())) m.put(r.get("id").asLong(), r.get("dataScope").asString());
    return m;
  }

  @Test
  @DisplayName("员工列表：每行带角色上的数据范围（库里的值认不出按 OWN 显示）；按 ALL / TEAM / OWN 筛结果精确（大小写不论），空着是全部；认不出的值 400 DATA_SCOPE_INVALID")
  void 员工列表的数据范围和筛选() throws Exception {
    Staff all = staff(role("ALL"), "范围全部");
    Staff team = staff(role("TEAM"), "范围本团队");
    Staff own = staff(role("OWN"), "范围名下");
    Staff odd = staff(role("XYZ"), "范围认不出");
    List<Long> ids = List.of(all.id(), team.id(), own.id(), odd.id());
    Cookie sa = login(staff("sa", "数据范围超管"), OFFICE_IP);

    assertThat(mine(staffList(sa, null), ids)).isEqualTo(Map.of(all.id(), "ALL", team.id(), "TEAM", own.id(), "OWN", odd.id(), "OWN"));
    assertThat(mine(staffList(sa, ""), ids)).as("空着是全部").hasSize(4);
    assertThat(mine(staffList(sa, "  "), ids)).as("空白也是全部").hasSize(4);

    for (String[] c : new String[][] {{"ALL", "ALL"}, {"TEAM", "TEAM"}, {"OWN", "OWN"}, {"team", "TEAM"}, {" own ", "OWN"}}) {
      JsonNode rows = staffList(sa, c[0]);
      assertThat(rows.valueStream().map(r -> r.get("dataScope").asString()).distinct().toList()).as(c[0] + "：每一行都是这个范围").containsExactly(c[1]);
      Map<Long, String> m = mine(rows, ids);
      Map<Long, String> want = new HashMap<>();
      if (c[1].equals("ALL")) want.put(all.id(), "ALL");
      if (c[1].equals("TEAM")) want.put(team.id(), "TEAM");
      if (c[1].equals("OWN")) {
        want.put(own.id(), "OWN");
        want.put(odd.id(), "OWN");
      }
      assertThat(m).as(c[0]).isEqualTo(want);
    }

    for (String bad : List.of("XYZ", "MINE", "全部")) {
      staffGet(sa, bad).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("DATA_SCOPE_INVALID"));
    }
  }

  @Test
  @DisplayName("本人的数据范围：每次请求从库里读进请求上下文（\"我是谁\"返回）；改了角色的数据范围下一次请求就变；认不出的值按最严的 OWN")
  void 我是谁带数据范围() throws Exception {
    String r = role("TEAM");
    Staff s = staff(r, "看自己的范围");
    Cookie c = login(s, OFFICE_IP);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(status().isOk()).andExpect(jsonPath("$.dataScope").value("TEAM"));
    jdbc.update("UPDATE role SET data_scope = 'OWN' WHERE code = ?", r);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(jsonPath("$.dataScope").value("OWN"));
    jdbc.update("UPDATE role SET data_scope = 'ALL' WHERE code = ?", r);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(jsonPath("$.dataScope").value("ALL"));
    jdbc.update("UPDATE role SET data_scope = 'everything' WHERE code = ?", r);
    getAs("/api/admin/me", OFFICE_IP, c).andExpect(jsonPath("$.dataScope").value("OWN"));
    // 内置角色：销售名下、销售主管本团队、超管全部（V2 种子）
    getAs("/api/admin/me", OFFICE_IP, login(staff("sl", "销售看范围"), OFFICE_IP)).andExpect(jsonPath("$.dataScope").value("OWN"));
    getAs("/api/admin/me", OFFICE_IP, login(staff("slm", "主管看范围"), OFFICE_IP)).andExpect(jsonPath("$.dataScope").value("TEAM"));
    getAs("/api/admin/me", OFFICE_IP, login(staff("sa", "超管看范围"), OFFICE_IP)).andExpect(jsonPath("$.dataScope").value("ALL"));
  }
}
