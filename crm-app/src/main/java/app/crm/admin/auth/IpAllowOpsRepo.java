package app.crm.admin.auth;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code crm admin-ip}（prod-blockers#1）读写 {@code admin_ip_allow}。登录时读白名单仍是 {@link StaffAuthRepo#ipAllow}。 */
@Repository
class IpAllowOpsRepo {
  record Row(long id, String cidr, String note, LocalDateTime createdAt) {}

  private final JdbcTemplate jdbc;

  IpAllowOpsRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  List<Row> rows() {
    return jdbc.query("SELECT id, cidr, note, created_at FROM admin_ip_allow ORDER BY id",
        (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getObject(4, LocalDateTime.class)));
  }

  /** 删之前锁住全部行（全表 FOR UPDATE，REPEATABLE READ 下连间隙一起锁）：必须在事务里调；全局锁顺序里是「后台 IP 白名单」层（LockOrder.ORDER） */
  List<Row> rowsForUpdate() {
    return jdbc.query("SELECT a.id, a.cidr, a.note, a.created_at FROM admin_ip_allow a ORDER BY a.id FOR UPDATE OF a",
        (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getObject(4, LocalDateTime.class)));
  }

  /** 加一行（created_by = 0：服务器命令，没有员工号）；同一写法已有返回 false（唯一键） */
  boolean insert(String cidr, String note, LocalDateTime now) {
    try {
      jdbc.update("INSERT INTO admin_ip_allow (cidr, note, created_by, created_at) VALUES (?, ?, 0, ?)", cidr, note, now);
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /** 按写法删一行；返回删掉几行 */
  int delete(String cidr) {
    return jdbc.update("DELETE FROM admin_ip_allow WHERE cidr = ?", cidr);
  }
}
