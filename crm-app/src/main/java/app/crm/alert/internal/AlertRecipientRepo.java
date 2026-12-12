package app.crm.alert.internal;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** alert_recipient 的读写（V10）。测试邮件状态不存表，读的时候按 test_mail_id 去发件箱取。 */
@Repository
class AlertRecipientRepo {
  record Row(long id, String category, String email, Long testMailId, LocalDateTime createdAt, String mailStatus) {}

  private final JdbcTemplate jdbc;

  AlertRecipientRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  List<Row> list() {
    return jdbc.query("SELECT a.id, a.category, a.email, a.test_mail_id, a.created_at, m.status AS mail_status FROM alert_recipient a"
        + " LEFT JOIN mail_outbox m ON m.id = a.test_mail_id ORDER BY a.category, a.id", (rs, i) -> new Row(rs.getLong("id"), rs.getString("category"),
        rs.getString("email"), longOf(rs.getObject("test_mail_id")), rs.getObject("created_at", LocalDateTime.class), rs.getString("mail_status")));
  }

  Row byId(long id) {
    List<Row> l = jdbc.query("SELECT a.id, a.category, a.email, a.test_mail_id, a.created_at, m.status AS mail_status FROM alert_recipient a"
        + " LEFT JOIN mail_outbox m ON m.id = a.test_mail_id WHERE a.id = ?", (rs, i) -> new Row(rs.getLong("id"), rs.getString("category"),
        rs.getString("email"), longOf(rs.getObject("test_mail_id")), rs.getObject("created_at", LocalDateTime.class), rs.getString("mail_status")), id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 同一类加锁（含间隙）：并发删到最后一个时只有一个能过（AC-08-56） */
  List<Long> lockCategory(String category) {
    return jdbc.queryForList("SELECT id FROM alert_recipient WHERE category = ? ORDER BY id FOR UPDATE", Long.class, category);
  }

  int countCategory(String category) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM alert_recipient WHERE category = ?", Integer.class, category);
    return n == null ? 0 : n;
  }

  long insert(String category, String email, Long staffId, LocalDateTime now) {
    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    jdbc.update(con -> {
      var ps = con.prepareStatement("INSERT INTO alert_recipient (category, email, test_mail_id, created_by, created_at) VALUES (?,?,NULL,?,?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, category);
      ps.setString(2, email);
      ps.setObject(3, staffId);
      ps.setObject(4, now);
      return ps;
    }, keys);
    Number id = keys.getKey();
    return id == null ? 0L : id.longValue();
  }

  void setTestMail(long id, long mailId) {
    jdbc.update("UPDATE alert_recipient SET test_mail_id = ? WHERE id = ?", mailId, id);
  }

  int delete(long id) {
    return jdbc.update("DELETE FROM alert_recipient WHERE id = ?", id);
  }

  List<String> emailsOf(String category) {
    return jdbc.queryForList("SELECT email FROM alert_recipient WHERE category = ? ORDER BY id", String.class, category);
  }

  /** JDBC 在不同驱动/语句下会把 BIGINT 给 Long 或 BigInteger，统一收口（D4-c 首次运行踩到） */
  private static Long longOf(Object v) {
    return v == null ? null : ((Number) v).longValue();
  }
}
