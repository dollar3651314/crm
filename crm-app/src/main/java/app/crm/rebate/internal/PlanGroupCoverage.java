package app.crm.rebate.internal;

import app.crm.mtsync.api.GroupCoverage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link GroupCoverage} 的实现（第 5 批 B5-5）：现在生效（ACTIVE）的方案版本里有这个组的格子就算配了。
 * 【默认，待产品确认】只要任一方案有这个组就不提醒"新增用户组·未配返佣 / 客户被移进没配返佣的组"；某个 IB 的方案没有这一组，由算佣按"链 × 格子"另提醒（6.4 第 7 步）。
 */
@Component
class PlanGroupCoverage implements GroupCoverage {
  private final JdbcTemplate jdbc;

  PlanGroupCoverage(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public boolean configured(String group) {
    if (group == null || group.isBlank()) return false;
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM plan_rule r JOIN plan_version v ON v.id = r.plan_version_id WHERE v.status = 'ACTIVE' AND r.group_name = ?",
        Integer.class, group);
    return n != null && n > 0;
  }
}
