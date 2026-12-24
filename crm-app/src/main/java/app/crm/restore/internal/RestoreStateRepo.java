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

  /** 恢复待确认，加锁读（见 {@code RestoreGate#pendingLocked}）；没有这一行 = 从没恢复过 = false */
  boolean pendingLocked() {
    List<Boolean> v = jdbc.queryForList("SELECT s.pending FROM restore_state s WHERE s.id = ? FOR SHARE OF s", Boolean.class, ROW);
    return !v.isEmpty() && Boolean.TRUE.equals(v.get(0));
  }

  /**
   * 认领启动后的一次性转换（条件更新、不先读）：pending 为真且还没转换过 → 记转换时刻，返回 true；做过了 / 不在恢复期 → false。
   * 调用方在同一个事务里做转换内容（B7-2），失败整个回滚，下次启动再认领。
   */
  boolean claimConversion(LocalDateTime now) {
    return jdbc.update("UPDATE restore_state SET converted_at_utc = ? WHERE id = ? AND pending = 1 AND converted_at_utc IS NULL", now, ROW) == 1;
  }

  /**
   * 确认（B7-4）：条件更新清 pending、写确认时刻；两个终端同时确认只有一个改得到（返回 true 的那个）。
   * 调用方在同一个事务里写记录和审计。
   */
  boolean confirm(LocalDateTime now) {
    return jdbc.update("UPDATE restore_state SET pending = 0, confirmed_at_utc = ? WHERE id = ? AND pending = 1", now, ROW) == 1;
  }

  /** 恢复确认命令的一行记录（预览、确认，拒绝的也记） */
  void insertConfirmLog(String kind, String result, String summaryJson, String digest, Integer input, Integer total, String operator, String actorName,
      String identityJson, LocalDateTime now) {
    jdbc.update("INSERT INTO restore_confirm_log (kind, result, summary_json, digest, input_count, total_count, operator, actor_name, identity_json, created_at)"
        + " VALUES (?,?,?,?,?,?,?,?,?,?)", kind, result, summaryJson, digest, input, total, operator == null ? "" : operator, actorName == null ? "" : actorName,
        identityJson, now);
  }

  /**
   * 确认后执行任务拿租约（自动提交的单条 UPDATE，按数据库时钟判过期）：只有已确认（pending = 0、confirmed_at 有值）才拿得到。
   * 放租约把到期设成 1970（研发做法 01 C106）。
   */
  boolean acquireResume(String owner, int minutes) {
    return jdbc.update("UPDATE restore_state SET resume_owner = ?, resume_until_utc = UTC_TIMESTAMP(3) + INTERVAL " + minutes + " MINUTE"
        + " WHERE id = ? AND pending = 0 AND confirmed_at_utc IS NOT NULL AND (resume_owner IS NULL OR resume_until_utc < UTC_TIMESTAMP(3))", owner, ROW) == 1;
  }

  void releaseResume(String owner) {
    jdbc.update("UPDATE restore_state SET resume_owner = NULL, resume_until_utc = '1970-01-01 00:00:01' WHERE id = ? AND resume_owner = ?", ROW, owner);
  }

  private static RestoreGate.State map(ResultSet rs, int i) throws SQLException {
    return new RestoreGate.State(rs.getBoolean(1), dt(rs.getTimestamp(2)), dt(rs.getTimestamp(3)), dt(rs.getTimestamp(4)), dt(rs.getTimestamp(5)), rs.getString(6),
        rs.getString(7), rs.getString(8));
  }

  private static LocalDateTime dt(Timestamp t) {
    return t == null ? null : t.toLocalDateTime();
  }
}
