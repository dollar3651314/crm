package app.crm.restore.internal;

import app.crm.restore.api.RestoreGate;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code restore_state}（单行表，id = 1；归 restore 模块）的读写。应用里不写 pending，只由服务器命令改 */
@Repository
class RestoreStateRepo {
  static final int ROW = 1;
  private final JdbcTemplate jdbc;

  RestoreStateRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  Optional<RestoreGate.State> read() {
    List<RestoreGate.State> v = jdbc.query("SELECT pending, restored_at_utc, restore_point_utc, converted_at_utc, confirmed_at_utc, operator, ack_text, backup_file"
        + " FROM restore_state WHERE id = ?", RestoreStateRepo::map, ROW);
    return v.stream().findFirst();
  }

  /**
   * 认领启动后的一次性转换（条件更新、不先读）：pending 为真且还没转换过 → 记转换时刻，返回 true；做过了 / 不在恢复期 → false。
   * 调用方在同一个事务里做转换内容（B7-2），失败整个回滚，下次启动再认领。
   */
  boolean claimConversion(LocalDateTime now) {
    return jdbc.update("UPDATE restore_state SET converted_at_utc = ? WHERE id = ? AND pending = 1 AND converted_at_utc IS NULL", now, ROW) == 1;
  }

  private static RestoreGate.State map(ResultSet rs, int i) throws SQLException {
    return new RestoreGate.State(rs.getBoolean(1), dt(rs.getTimestamp(2)), dt(rs.getTimestamp(3)), dt(rs.getTimestamp(4)), dt(rs.getTimestamp(5)), rs.getString(6),
        rs.getString(7), rs.getString(8));
  }

  private static LocalDateTime dt(Timestamp t) {
    return t == null ? null : t.toLocalDateTime();
  }
}
