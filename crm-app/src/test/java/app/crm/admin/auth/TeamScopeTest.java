package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * 团队（第 5 批我方先给第 7 项，Q5 Amos 12-20 定 A；V43）：超管建团队、新建销售带团队、给主管设团队 →
 * 主管（数据范围"本团队"）能看到本团队成员名下的客户，看不到别的团队的；打开别的团队的客户 404 并记"越权访问"。
 */
class TeamScopeTest extends AdminTestSupport {
  private static int seq;

  long team(Cookie sa, String name) throws Exception {
    return body(postJson("/api/admin/teams", OFFICE_IP, Map.of("name", name, "reason", "建团队", "confirm", true), sa).andExpect(status().isOk()))
        .get("id").asLong();
  }

  void setTeam(Cookie sa, long staffId, long teamId) throws Exception {
    postJson("/api/admin/staff/" + staffId + "/team", OFFICE_IP, Map.of("teamId", teamId, "reason", "调团队", "confirm", true), sa).andExpect(status().isOk());
  }

  long customer(Long salesId) {
    String no = "T" + System.nanoTime() % 1_000_000_000L + (++seq);
    String email = no.toLowerCase() + "@example.test";
    jdbc.update("INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, sales_id, ref_source, created_at, updated_at)"
        + " VALUES (?,?,?,?, 'x', 'CN', 'ACTIVE', ?, '自然流量', ?, ?)", no, email, email, no, salesId, LocalDateTime.now(), LocalDateTime.now());
    return jdbc.queryForObject("SELECT id FROM customer WHERE customer_no = ?", Long.class, no);
  }

  List<Long> visible(Cookie who) throws Exception {
    JsonNode p = body(getAs("/api/admin/customers?size=50", OFFICE_IP, who).andExpect(status().isOk()));
    List<Long> ids = new ArrayList<>();
    for (JsonNode r : p.get("items")) ids.add(r.get("id").asLong());
    return ids;
  }

  int denied(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = '越权访问' AND actor_type = 'STAFF' AND actor_id = ?", Integer.class, staffId);
  }

  /** 这位员工写的审计条数（被拒的写操作要核对没多写） */
  long audits(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ?", Long.class, staffId);
  }

  long segments(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log WHERE staff_id = ?", Long.class, staffId);
  }

  long openSegments(long staffId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log WHERE staff_id = ? AND effective_to_mt5_utc IS NULL", Long.class, staffId);
  }

  @Test
  @DisplayName("AC-07-54 前提 / R-31-02 主流程：主管王五带张三（同一团队），李四在别的团队 → 王五看得到自己和张三名下的客户、看不到李四的；"
      + "打开李四名下的客户 404 + 越权访问；张三（名下）只看自己的；李四换进王五的团队后，王五下一次请求就看得到")
  void 主管看本团队() throws Exception {
    Staff saStaff = staff("sa", "团队超管");
    Cookie sa = login(saStaff, OFFICE_IP);
    long t1 = team(sa, "华东一组" + System.nanoTime());
    long t2 = team(sa, "华东二组" + System.nanoTime());

    // 新建销售要选团队（R-14-05）：不带 → 400 TEAM_REQUIRED（不建员工、不写审计），带了 → 写第一段（不设起点）
    long staff0 = jdbc.queryForObject("SELECT COUNT(*) FROM staff", Long.class);
    long a0 = audits(saStaff.id());
    postJson("/api/admin/staff", OFFICE_IP, Map.of("email", "nt" + System.nanoTime() + "@example.test", "name", "没团队", "roleId", roleId("sl"),
        "reason", "r", "confirm", true), sa).andExpect(jsonPath("$.code").value("TEAM_REQUIRED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff", Long.class)).isEqualTo(staff0);
    assertThat(audits(saStaff.id())).isEqualTo(a0);
    long invited = body(postJson("/api/admin/staff", OFFICE_IP, Map.of("email", "wt" + System.nanoTime() + "@example.test", "name", "带团队", "roleId",
        roleId("sl"), "teamId", t1, "reason", "r", "confirm", true), sa).andExpect(status().isOk())).get("id").asLong();
    assertThat(jdbc.queryForObject("SELECT team_id FROM staff_team_log WHERE staff_id = ? AND effective_from_mt5_utc IS NULL AND effective_to_mt5_utc IS NULL",
        Long.class, invited)).isEqualTo(t1);

    Staff wang = staff("slm", "王五");
    Staff zhang = staff("sl", "张三");
    Staff li = staff("sl", "李四");
    setTeam(sa, wang.id(), t1);
    setTeam(sa, zhang.id(), t1);
    setTeam(sa, li.id(), t2);
    long cWang = customer(wang.id());
    long cZhang = customer(zhang.id());
    long cLi = customer(li.id());

    Cookie wangC = login(wang, OFFICE_IP);
    assertThat(visible(wangC)).contains(cWang, cZhang).doesNotContain(cLi);
    // B6-9 LB-2：客户列表接口收时间段（注册时间）：包含建单那天的时间段看得到（客户按真实时间建，不用测试时钟的快捷值）；很久以前那天看不到；快捷值不认识 400
    java.time.LocalDate d = java.time.LocalDate.now(java.time.ZoneOffset.UTC);
    assertThat(body(getAs("/api/admin/customers?size=50&from=" + d.minusDays(2) + "&to=" + d.plusDays(2), OFFICE_IP, wangC).andExpect(status().isOk())).get("items").findValues("id"))
        .extracting(JsonNode::asLong).contains(cWang, cZhang).doesNotContain(cLi);
    assertThat(body(getAs("/api/admin/customers?size=50&from=2001-01-01&to=2001-01-02", OFFICE_IP, wangC).andExpect(status().isOk())).get("items"))
        .isEmpty();
    getAs("/api/admin/customers?size=50&span=90d", OFFICE_IP, wangC).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("BAD_RANGE"));
    getAs("/api/admin/customers/" + cZhang, OFFICE_IP, wangC).andExpect(status().isOk());
    int d0 = denied(wang.id());
    getAs("/api/admin/customers/" + cLi, OFFICE_IP, wangC).andExpect(status().isNotFound());
    assertThat(denied(wang.id())).as("别的团队的客户：404 并记一条越权访问").isEqualTo(d0 + 1);

    Cookie zhangC = login(zhang, OFFICE_IP);
    assertThat(visible(zhangC)).contains(cZhang).doesNotContain(cWang, cLi);

    // 李四换进一组：旧段关、新段开（同一个生效时刻），王五下一次请求就看得到
    setTeam(sa, li.id(), t1);
    assertThat(openSegments(li.id())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log WHERE staff_id = ? AND team_id = ? AND effective_to_mt5_utc IS NOT NULL", Long.class,
        li.id(), t2)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log a JOIN staff_team_log b ON b.staff_id = a.staff_id AND b.effective_from_mt5_utc = a.effective_to_mt5_utc"
        + " WHERE a.staff_id = ?", Long.class, li.id())).as("新段起点 = 旧段止点").isEqualTo(1);
    assertThat(visible(wangC)).contains(cWang, cZhang, cLi);
  }

  @Test
  @DisplayName("越权反例：没有 XT-01 的主管给自己 / 别人设团队、建团队 → 403、记越权访问，团队段和团队表都不变；改成销售角色要先有团队")
  void 设团队要XT01() throws Exception {
    Staff saStaff = staff("sa", "团队超管2");
    Cookie sa = login(saStaff, OFFICE_IP);
    long t1 = team(sa, "华南一组" + System.nanoTime());
    long t2 = team(sa, "华南二组" + System.nanoTime());
    Staff wang = staff("slm", "王五二");
    Staff li = staff("sl", "李四二");
    setTeam(sa, wang.id(), t1);
    setTeam(sa, li.id(), t2);
    Cookie wangC = login(wang, OFFICE_IP);
    long teams0 = jdbc.queryForObject("SELECT COUNT(*) FROM team", Long.class);
    long segs0 = jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log", Long.class);
    int d0 = denied(wang.id());

    postJson("/api/admin/staff/" + li.id() + "/team", OFFICE_IP, Map.of("teamId", t1, "reason", "拉进来", "confirm", true), wangC).andExpect(status().isForbidden());
    postJson("/api/admin/staff/" + wang.id() + "/team", OFFICE_IP, Map.of("teamId", t2, "reason", "换过去", "confirm", true), wangC).andExpect(status().isForbidden());
    postJson("/api/admin/teams", OFFICE_IP, Map.of("name", "私建", "reason", "r", "confirm", true), wangC).andExpect(status().isForbidden());

    assertThat(denied(wang.id())).isEqualTo(d0 + 3);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team", Long.class)).isEqualTo(teams0);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM staff_team_log", Long.class)).isEqualTo(segs0);
    assertThat(jdbc.queryForObject("SELECT team_id FROM staff_team_log WHERE open_staff = ?", Long.class, li.id())).isEqualTo(t2);

    // 同一个团队不算换（段不变、不写审计）；改成销售要先有团队（角色不变、不写审计）
    long a0 = audits(saStaff.id());
    long liSegs = segments(li.id());
    postJson("/api/admin/staff/" + li.id() + "/team", OFFICE_IP, Map.of("teamId", t2, "reason", "r", "confirm", true), sa).andExpect(jsonPath("$.code").value("SAME_TEAM"));
    assertThat(segments(li.id())).isEqualTo(liSegs);
    assertThat(audits(saStaff.id())).isEqualTo(a0);
    Staff ops = staff("cs", "客服无团队");
    long a1 = audits(saStaff.id());
    long role0 = jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, ops.id());
    postJson("/api/admin/staff/" + ops.id() + "/role", OFFICE_IP, Map.of("roleId", roleId("sl"), "reason", "r", "confirm", true), sa)
        .andExpect(jsonPath("$.code").value("TEAM_REQUIRED"));
    assertThat(jdbc.queryForObject("SELECT role_id FROM staff WHERE id = ?", Long.class, ops.id())).isEqualTo(role0);
    assertThat(audits(saStaff.id())).isEqualTo(a1);
    assertThat(segments(ops.id())).isZero();
    setTeam(sa, ops.id(), t1);
    postJson("/api/admin/staff/" + ops.id() + "/role", OFFICE_IP, Map.of("roleId", roleId("sl"), "reason", "r", "confirm", true), sa).andExpect(status().isOk());
  }
}
