package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.arch.LeftoverRowsGuard;
import app.crm.arch.TestRows;
import app.crm.common.error.BizException;
import app.crm.common.guard.NonProductionOnly;
import app.crm.common.guard.ProductionGuard;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;

/**
 * crm-demo-env#1：{@code crm demo-seed} 拿"演示管理员"邀请令牌的服务器命令接口 {@code /internal/ops/demo-admin}（只在测试环境）。
 * 拒绝类都核对：真被拒、员工和邀请没多、审计条数（被拒的经办人不合格那一类按规矩多一条"拒绝·服务器命令"）。
 */
class DemoOpsTest extends AdminTestSupport {
  @Autowired
  OpsController ops;
  @Autowired
  InviteService invites;

  ResultActions post(String token, Map<String, Object> body) throws Exception {
    var b = MockMvcRequestBuilders.post("/internal/ops/demo-admin").contentType("application/json").content(JSON.writeValueAsString(body));
    if (token != null) b.header("X-Crm-Ops", token);
    return mvc.perform(b);
  }

  long count(String sql, Object... args) {
    return jdbc.queryForObject(sql, Long.class, args);
  }

  long demoStaff() {
    return count("SELECT COUNT(*) FROM staff WHERE email_lc = ?", StaffService.DEMO_ADMIN_EMAIL);
  }

  long liveInvites() {
    return count("SELECT COUNT(*) FROM staff_invite i JOIN staff s ON s.id = i.staff_id WHERE s.email_lc = ? AND i.used_at IS NULL AND i.revoked_at IS NULL",
        StaffService.DEMO_ADMIN_EMAIL);
  }

  @Test
  @DisplayName("crm-demo-env#1 演示管理员：新建（已邀请的超管、令牌能用、记高危审计）→ 再要一次作废旧令牌发新的 → 激活后再要 409、什么都不多；没令牌 / 令牌不对 404、什么都不留")
  void demoAdmin() throws Exception {
    // 残留行检查（arch/LeftoverRowsGuard）：本用例造的演示管理员用例结束删掉；在方法里记起点（上下文起来、表已建好以后）
    LeftoverRowsGuard.Marks rowMarks = TestRows.mark();
    try {
      assertThat(demoStaff()).as("前提：库里还没有演示管理员").isZero();
      long audits = count("SELECT COUNT(*) FROM audit_log");
      long staffN = count("SELECT COUNT(*) FROM staff");

      // 没令牌、令牌不对：404，员工、审计都没动
      post(null, Map.of("operator", "测试", "identity", Map.of("path", "ssh"))).andExpect(status().isNotFound());
      post("x" + ops.tokenForTests(), Map.of("operator", "测试", "identity", Map.of("path", "ssh"))).andExpect(status().isNotFound());
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN);
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits);

      // 新建
      String body = post(ops.tokenForTests(), Map.of("operator", "测试", "identity", Map.of("path", "ssh"))).andExpect(status().isOk())
          .andReturn().getResponse().getContentAsString();
      JsonNode first = JSON.readTree(body);
      assertThat(first.path("email").asString()).isEqualTo(StaffService.DEMO_ADMIN_EMAIL);
      String token1 = first.path("token").asString();
      assertThat(token1).isNotBlank();
      Map<String, Object> row = jdbc.queryForMap("SELECT s.id, s.status, s.name, r.code FROM staff s JOIN role r ON r.id = s.role_id WHERE s.email_lc = ?",
          StaffService.DEMO_ADMIN_EMAIL);
      assertThat(row.get("status")).isEqualTo("INVITED");
      assertThat(row.get("name")).isEqualTo("演示管理员");
      assertThat(row.get("code")).as("超管：灌数要做审批、申请 IB、建返佣方案").isEqualTo("sa");
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
      assertThat(liveInvites()).isEqualTo(1);
      assertThat(invites.check(token1, OFFICE_IP).name()).isEqualTo("演示管理员");
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 1);
      Map<String, Object> a = jdbc.queryForMap("SELECT actor_type, actor_name, action, high_risk FROM audit_log ORDER BY id DESC LIMIT 1");
      assertThat(a.get("actor_type")).isEqualTo("SERVER_CMD");
      assertThat(a.get("actor_name")).isEqualTo("服务器命令·测试");
      assertThat(a.get("action")).isEqualTo("演示管理员·新建");
      assertThat(a.get("high_risk")).isEqualTo(true);

      // 再要一次（还没激活）：旧令牌作废、发新的，员工不多
      String token2 = JSON.readTree(post(ops.tokenForTests(), Map.of("operator", "测试", "identity", Map.of("path", "ssh"))).andExpect(status().isOk())
          .andReturn().getResponse().getContentAsString()).path("token").asString();
      assertThat(token2).isNotEqualTo(token1);
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
      assertThat(liveInvites()).isEqualTo(1);
      assertThatThrownBy(() -> invites.check(token1, OFFICE_IP)).isInstanceOf(BizException.class);
      assertThat(invites.check(token2, OFFICE_IP).name()).isEqualTo("演示管理员");
      assertThat(jdbc.queryForObject("SELECT action FROM audit_log ORDER BY id DESC LIMIT 1", String.class)).isEqualTo("演示管理员·重发邀请");
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 2);

      // 经办人不合格：400，员工、邀请没动，只多一条"拒绝·服务器命令"
      post(ops.tokenForTests(), Map.of("operator", "", "identity", Map.of("path", "ssh"))).andExpect(status().isBadRequest())
          .andExpect(jsonPath("$.code").value("OPERATOR_REQUIRED"));
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
      assertThat(liveInvites()).isEqualTo(1);
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 3);
      assertThat(jdbc.queryForObject("SELECT action FROM audit_log ORDER BY id DESC LIMIT 1", String.class)).isEqualTo("拒绝·服务器命令");

      // 激活以后（演示数据灌过了）：409，邀请、员工、审计都不多
      jdbc.update("UPDATE staff SET status = 'ACTIVE' WHERE email_lc = ?", StaffService.DEMO_ADMIN_EMAIL);
      post(ops.tokenForTests(), Map.of("operator", "测试", "identity", Map.of("path", "ssh"))).andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("DEMO_ADMIN_ACTIVE"));
      assertThat(count("SELECT COUNT(*) FROM staff")).isEqualTo(staffN + 1);
      assertThat(liveInvites()).isEqualTo(1);
      assertThat(count("SELECT COUNT(*) FROM audit_log")).isEqualTo(audits + 3);
    } finally {
      TestRows.deleteSince(rowMarks);
    }
  }

  @Test
  @DisplayName("crm-demo-env#1 演示管理员接口只给测试环境：类上有非生产 profile 和 @NonProductionOnly（生产配置不注册；注册了 ProductionGuard 拒绝启动）")
  void nonProductionOnly() {
    Profile p = DemoOpsController.class.getAnnotation(Profile.class);
    assertThat(p).isNotNull();
    assertThat(p.value()).containsExactly(ProductionGuard.NON_PROD);
    assertThat(DemoOpsController.class.isAnnotationPresent(NonProductionOnly.class)).isTrue();
  }
}
