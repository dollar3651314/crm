package app.crm.admin.auth;

import app.crm.common.audit.AuditObjectNames;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 审计日志页里员工、角色两种对象的显示名（{@link AuditObjectNames}；PR #18 产品审查 🔴1）：员工写名字、角色写角色名。
 * 只给超管（看全部审计的人本来就能在员工页、角色页看到这些名字）；只看"资金"类的人不给，页面显示"员工 #12"。
 */
@Configuration
class AuditNames {
  @Bean
  AuditObjectNames staffAuditNames(JdbcTemplate jdbc) {
    return names("staff", "SELECT id, name FROM staff WHERE id IN ", jdbc);
  }

  @Bean
  AuditObjectNames roleAuditNames(JdbcTemplate jdbc) {
    return names("role", "SELECT id, name FROM role WHERE id IN ", jdbc);
  }

  private static AuditObjectNames names(String type, String sql, JdbcTemplate jdbc) {
    return new AuditObjectNames() {
      @Override
      public String objectType() {
        return type;
      }

      @Override
      public Map<String, String> names(Collection<String> ids, boolean superAdmin) {
        List<Long> n = AuditObjectNames.numericIds(ids);
        if (!superAdmin || n.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query(sql + "(" + String.join(",", Collections.nCopies(n.size(), "?")) + ")", rs -> {
          out.put(String.valueOf(rs.getLong(1)), rs.getString(2));
        }, n.toArray());
        return out;
      }
    };
  }
}
