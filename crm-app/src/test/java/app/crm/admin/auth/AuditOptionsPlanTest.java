package app.crm.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import app.crm.common.audit.AuditQuery;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 审计筛选项的执行计划（PR #18 运维安全审查 🟡1）：50 万行时，超管查 12 个月的经办人筛选项走了 V5 新加的 idx_audit_actor_at（整个索引扫描、每行回表），
 * 6.6 秒超时；不让它用这个索引 0.33 秒。这里灌 10 万行（12 个月、10 个类别、40 个经办人；只灌一次，库里已经有就不再灌），看两样：
 * ① 这条 SQL 的执行计划不走 idx_audit_actor_at、也不是整个索引扫描（type = index）；② 超管 12 个月的筛选项接口 1 秒以内。
 * 灌的行对象类型是 perf、对象号是 perf-N（不是纯数字：别的用例有只按 object_id 查员工、审批单的，纯数字会撞上），不影响别的用例。
 */
class AuditOptionsPlanTest extends ApprovalTestSupport {
  static final int ROWS = 100_000;

  void fill() {
    long have = count("SELECT COUNT(*) FROM audit_log WHERE object_type = 'perf'");
    if (have >= ROWS) return;
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    String digits = "(SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6"
        + " UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
    // n = 0 … 99999：时间均匀铺在最近 360 天，类别 10 种轮流，经办人 40 个
    jdbc.update("INSERT INTO audit_log (actor_type, actor_id, actor_name, at_utc, category, object_type, object_id, action, high_risk)"
        + " SELECT 'STAFF', 9000000 + MOD(n, 40), CONCAT('压测经办人', MOD(n, 40)), TIMESTAMPADD(SECOND, -n * 311, ?),"
        + " ELT(MOD(n, 10) + 1, '账号与权限', '客户资料', '证件查看', '审批', '资金', '返佣', 'IB 结构', '销售', '风控', '系统'), 'perf', CONCAT('perf-', n),"
        + " CONCAT('压测动作', MOD(n, 20)), 0"
        + " FROM (SELECT a.d + 10 * b.d + 100 * c.d + 1000 * e.d + 10000 * f.d AS n FROM " + digits + " a, " + digits + " b, " + digits + " c, " + digits
        + " e, " + digits + " f) x", Timestamp.valueOf(now.minusSeconds(1)));
    jdbc.execute("ANALYZE TABLE audit_log");
  }

  @Test
  @DisplayName("超管查 12 个月的经办人筛选项：执行计划不走 idx_audit_actor_at、不是整个索引扫描；接口 1 秒以内（10 万行）")
  void 筛选项不走经办人索引() throws Exception {
    fill();
    LocalDateTime end = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusDays(1);
    LocalDateTime start = end.minusMonths(12).minusDays(1);
    String where = " WHERE 1 = 1 AND a.at_utc >= ? AND a.at_utc < ?";
    List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + AuditQuery.actorsSql(where), Timestamp.valueOf(start), Timestamp.valueOf(end),
        AuditQuery.OPTIONS_MAX);
    Map<String, Object> row = plan.get(0);
    assertThat(String.valueOf(row.get("key"))).as("执行计划：" + plan).isNotEqualTo("idx_audit_actor_at");
    assertThat(String.valueOf(row.get("type"))).as("执行计划：" + plan).isNotEqualTo("index");
    Who sa = who("sa", "超管P1");
    var req = get("/api/admin/audit/options?span=all").with(r -> {
      r.setRemoteAddr(OFFICE_IP);
      return r;
    }).cookie(sa.c());
    mvc.perform(req).andExpect(status().isOk());
    long best = Long.MAX_VALUE;
    for (int k = 0; k < 3; k++) {
      long t = System.nanoTime();
      mvc.perform(req).andExpect(status().isOk());
      best = Math.min(best, (System.nanoTime() - t) / 1_000_000);
    }
    assertThat(best).as("超管 12 个月筛选项（毫秒）").isLessThan(1000);
  }
}
