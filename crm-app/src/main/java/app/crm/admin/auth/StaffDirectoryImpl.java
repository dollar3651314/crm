package app.crm.admin.auth;

import app.crm.admin.api.StaffDirectory;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link StaffDirectory} 的实现：普通读（一致性读，不加锁）。通知中心在审批事务的最后调它，锁顺序里员工行在审批单之前，
 * 这里不能再去锁员工行（不用 FOR SHARE / FOR UPDATE）。
 */
@Component
class StaffDirectoryImpl implements StaffDirectory {
  private final JdbcTemplate jdbc;

  StaffDirectoryImpl(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public boolean active(long staffId) {
    List<String> s = jdbc.queryForList("SELECT status FROM staff WHERE id = ?", String.class, staffId);
    return !s.isEmpty() && "ACTIVE".equals(s.get(0));
  }

  @Override
  public List<Long> activeWithPerm(String perm) {
    return jdbc.queryForList("SELECT s.id FROM staff s JOIN role r ON r.id = s.role_id WHERE s.status = 'ACTIVE' AND r.status = 'ACTIVE'"
        + " AND (r.code = 'sa' OR EXISTS (SELECT 1 FROM role_permission p WHERE p.role_id = r.id AND p.perm_code = ?)) ORDER BY s.id", Long.class, perm);
  }

  @Override
  public String name(long staffId) {
    List<String> n = jdbc.queryForList("SELECT name FROM staff WHERE id = ?", String.class, staffId);
    return n.isEmpty() ? null : n.get(0);
  }
}
