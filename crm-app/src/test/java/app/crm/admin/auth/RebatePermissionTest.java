package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 返佣读接口的权限（第 5 批 B5-1；Amos 2026-12-20 定"FY-01～04 任一即可查看"）。
 *
 * <p>读接口（方案列表、方案详情、链列表、options）声明 {@code @RequiresPermission({"FY-01","FY-02","FY-03","FY-04"})}，任一即可；
 * 写接口、应用预览、复核详情照旧只认自己那一个权限点。角色在用例里现建、只带给定权限点（内置角色的权限表会变，用例不靠它）。
 */
class RebatePermissionTest extends AdminTestSupport {
  static final String BASE = "/api/admin/rebate";
  static final List<String> READS = List.of(BASE + "/plans", BASE + "/options");
  /** 不存在的方案：过了鉴权就到业务层，回 404 PLAN_NOT_FOUND；没过鉴权是 403 */
  static final List<String> READS_404 = List.of(BASE + "/plans/0", BASE + "/plans/0/chains");

  private int seq;

  String role(String... perms) {
    String real = "RBP_" + (++seq) + "_" + app.crm.testsupport.TestNames.suffix();
    jdbc.update("INSERT INTO role (code, name, data_scope, builtin, status, created_at) VALUES (?,?, 'ALL', 0, 'ACTIVE', UTC_TIMESTAMP(3))", real, real);
    long id = roleId(real);
    for (String p : perms) jdbc.update("INSERT INTO role_permission (role_id, perm_code) VALUES (?,?)", id, p);
    return real;
  }

  record Who(Staff s, Cookie c) {}

  Who who(String... perms) throws Exception {
    Staff s = staff(role(perms), "Rebate Perm " + seq);
    return new Who(s, login(s, OFFICE_IP));
  }

  long denied(Who w) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_type = 'STAFF' AND actor_id = ? AND action = '越权访问'", Long.class, w.s().id());
  }

  ResultActions putJson(String url, Map<String, ?> body, Cookie c) throws Exception {
    return mvc.perform(put(url).with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)).cookie(c));
  }

  void canRead(Who w) throws Exception {
    for (String u : READS) getAs(u, OFFICE_IP, w.c()).andExpect(status().isOk());
    for (String u : READS_404) getAs(u, OFFICE_IP, w.c()).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("PLAN_NOT_FOUND"));
    assertThat(denied(w)).isZero();
  }

  @Test
  @DisplayName("返佣读接口：只有 FY-01、只有 FY-02、只有 FY-03、只有 FY-04 的员工各自都能看方案列表、方案详情、链列表、options")
  void anyRebatePermCanRead() throws Exception {
    for (String p : List.of("FY-01", "FY-02", "FY-03", "FY-04")) canRead(who(p));
  }

  @Test
  @DisplayName("返佣读接口：没有任何 FY 权限点的员工（只有 KH-01）四个读接口都 403，每次记一条越权访问")
  void noRebatePermCannotRead() throws Exception {
    Who w = who("KH-01");
    for (String u : READS) getAs(u, OFFICE_IP, w.c()).andExpect(status().isForbidden());
    for (String u : READS_404) getAs(u, OFFICE_IP, w.c()).andExpect(status().isForbidden());
    assertThat(denied(w)).isEqualTo(READS.size() + READS_404.size());
  }

  /** 审计里除"越权访问"以外的条数（被拒的写操作不许多出业务审计） */
  long audits() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action <> '越权访问'", Long.class);
  }

  /** 返佣发起会写的行：方案、方案版本、链路额度版本、在审登记、审批单 */
  long rebateRows() {
    return jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM rebate_plan) + (SELECT COUNT(*) FROM plan_version) + (SELECT COUNT(*) FROM chain_quota_version)"
        + " + (SELECT COUNT(*) FROM review_scope) + (SELECT COUNT(*) FROM approval)", Long.class);
  }

  @Test
  @DisplayName("返佣写接口仍只认各自权限点：有其余三个 FY 也不能新建 / 存草稿 / 提交方案（FY-01）、应用方案和应用预览（FY-03）、改链路额度（FY-02）、看复核详情（FY-04）；被拒的写操作不多审计、不多返佣行")
  void writesStillNeedOwnPerm() throws Exception {
    Who noFy01 = who("FY-02", "FY-03", "FY-04");
    long a = audits();
    long r = rebateRows();
    postJson(BASE + "/plans", OFFICE_IP, Map.of("name", "x", "cells", List.of()), noFy01.c()).andExpect(status().isForbidden());
    assertThat(audits()).isEqualTo(a);
    assertThat(rebateRows()).isEqualTo(r);
    putJson(BASE + "/plans/0/draft", Map.of("cells", List.of()), noFy01.c()).andExpect(status().isForbidden());
    assertThat(audits()).isEqualTo(a);
    assertThat(rebateRows()).isEqualTo(r);
    postJson(BASE + "/plans/0/submit", OFFICE_IP, Map.of("cells", List.of(), "reason", "x"), noFy01.c()).andExpect(status().isForbidden());
    assertThat(audits()).isEqualTo(a);
    assertThat(rebateRows()).isEqualTo(r);
    assertThat(denied(noFy01)).isEqualTo(3);

    Who noFy03 = who("FY-01", "FY-02", "FY-04");
    a = audits();
    postJson(BASE + "/plans/0/apply", OFFICE_IP, Map.of("topIbId", 1, "reason", "x"), noFy03.c()).andExpect(status().isForbidden());
    assertThat(audits()).isEqualTo(a);
    assertThat(rebateRows()).isEqualTo(r);
    getAs(BASE + "/plans/0/apply-preview?topIbId=1", OFFICE_IP, noFy03.c()).andExpect(status().isForbidden());
    assertThat(denied(noFy03)).isEqualTo(2);

    Who noFy02 = who("FY-01", "FY-03", "FY-04");
    a = audits();
    postJson(BASE + "/chains/1/quota", OFFICE_IP, Map.of("reason", "x", "rates", List.of()), noFy02.c()).andExpect(status().isForbidden());
    assertThat(audits()).isEqualTo(a);
    assertThat(rebateRows()).isEqualTo(r);
    assertThat(denied(noFy02)).isEqualTo(1);

    Who noFy04 = who("FY-01", "FY-02", "FY-03");
    getAs(BASE + "/reviews/RB-0", OFFICE_IP, noFy04.c()).andExpect(status().isForbidden());
    assertThat(denied(noFy04)).isEqualTo(1);
  }
}
