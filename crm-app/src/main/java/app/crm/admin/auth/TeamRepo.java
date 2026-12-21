package app.crm.admin.auth;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 团队、员工团队段（V43）的读写；表归 admin 模块 */
@Repository
class TeamRepo {
  private final JdbcTemplate jdbc;

  TeamRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  record Team(long id, String name, String status) {}

  List<Map<String, Object>> list() {
    return jdbc.queryForList("SELECT t.id, t.name, t.status, (SELECT COUNT(*) FROM staff_team_log l WHERE l.team_id = t.id AND l.open_staff IS NOT NULL) AS members"
        + " FROM team t ORDER BY t.id");
  }

  Team byId(long id) {
    List<Team> r = jdbc.query("SELECT id, name, status FROM team WHERE id = ?", (rs, i) -> new Team(rs.getLong(1), rs.getString(2), rs.getString(3)), id);
    return r.isEmpty() ? null : r.get(0);
  }

  long insert(String name, long by, LocalDateTime now) {
    jdbc.update("INSERT INTO team (name, status, created_by, created_at) VALUES (?, 'ACTIVE', ?, ?)", name, by, now);
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  /** 员工当前所在的团队（当前段）；没有为空。普通读 */
  Long currentTeam(long staffId) {
    List<Long> r = jdbc.queryForList("SELECT team_id FROM staff_team_log WHERE open_staff = ?", Long.class, staffId);
    return r.isEmpty() ? null : r.get(0);
  }

  /** 团队当前的成员（当前段在这个团队的员工号） */
  List<Long> currentMembers(long teamId) {
    return jdbc.queryForList("SELECT staff_id FROM staff_team_log WHERE team_id = ? AND open_staff IS NOT NULL ORDER BY staff_id", Long.class, teamId);
  }

  /** 关掉员工的当前段（调用方已锁员工行）；返回关掉几段（0 或 1） */
  int closeOpen(long staffId, LocalDateTime at) {
    return jdbc.update("UPDATE staff_team_log SET effective_to_mt5_utc = ? WHERE staff_id = ? AND effective_to_mt5_utc IS NULL", at, staffId);
  }

  /** 开一段（from 为空 = 第一段，不设起点）；调用方已锁员工行 */
  void open(long staffId, long teamId, LocalDateTime from, long by, LocalDateTime now) {
    jdbc.update("INSERT INTO staff_team_log (staff_id, team_id, effective_from_mt5_utc, created_by, created_at) VALUES (?, ?, ?, ?, ?)", staffId, teamId, from, by, now);
  }

  /** 员工当前所在的团队（列表、详情显示用）；没有为空 */
  Team currentTeamOf(long staffId) {
    List<Team> r = jdbc.query("SELECT t.id, t.name, t.status FROM staff_team_log l JOIN team t ON t.id = l.team_id WHERE l.open_staff = ?",
        (rs, i) -> new Team(rs.getLong(1), rs.getString(2), rs.getString(3)), staffId);
    return r.isEmpty() ? null : r.get(0);
  }
}
