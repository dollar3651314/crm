package app.crm.alert.internal;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * alert_recipient 的读写（V10，第 1 批 D4-c）。测试邮件状态不存表，读的时候按 test_mail_id 去发件箱取（mail_outbox 归 notify 模块，这里只读）。
 * 加锁读只锁这一张表（全局锁顺序里的"提醒邮箱"层，项目地图第 4 节第 34 条）。
 */
@Repository
class AlertRecipientRepo {
  record Row(long id, String category, String email, Long testMailId, LocalDateTime createdAt, String mailStatus) {}

  /** 锁住时读到的一行（id、邮箱） */
  record Locked(long id, String email) {}

  private static final String COLS = "SELECT a.id, a.category, a.email, a.test_mail_id, a.created_at, m.status AS mail_status FROM alert_recipient a"
      + " LEFT JOIN mail_outbox m ON m.id = a.test_mail_id";

  private final JdbcTemplate jdbc;

  AlertRecipientRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static Row row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
    return new Row(rs.getLong("id"), rs.getString("category"), rs.getString("email"), longOf(rs.getObject("test_mail_id")),
        rs.getObject("created_at", LocalDateTime.class), rs.getString("mail_status"));
  }

  List<Row> list() {
    return jdbc.query(COLS + " ORDER BY a.category, a.id", AlertRecipientRepo::row);
  }

  Row byId(long id) {
    List<Row> l = jdbc.query(COLS + " WHERE a.id = ?", AlertRecipientRepo::row, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 已经填了邮箱的类别 */
  List<String> filledCategories() {
    return jdbc.queryForList("SELECT DISTINCT a.category FROM alert_recipient a", String.class);
  }

  /** 锁住一类的全部行（按 id 排）：并发删到最后一个时排队，后到的看到锁住时的行数（AC-08-56）。不能用普通 SELECT / COUNT(*)（读的是事务快照） */
  List<Locked> lockCategory(String category) {
    return jdbc.query("SELECT a.id, a.email FROM alert_recipient a WHERE a.category = ? ORDER BY a.id FOR UPDATE OF a",
        (rs, i) -> new Locked(rs.getLong("id"), rs.getString("email")), category);
  }

  /** 锁住一行（重发测试邮件：同一行同时点两次只发一封） */
  Row lockOne(long id) {
    List<Long> l = jdbc.queryForList("SELECT a.id FROM alert_recipient a WHERE a.id = ? FOR UPDATE OF a", Long.class, id);
    return l.isEmpty() ? null : byId(id);
  }

  /**
   * 插一行，返回 id；同一类里已有这个邮箱（别人刚加了同一个）返回 -1。三方同时插同一个唯一键时（例如用例的闸门 + 两个添加），InnoDB 等唯一键的
   * 两方都先拿共享锁、再要排它锁，其中一方会被判死锁、整个事务已回滚：那也是"别人同时加了同一个"，同样返回 -1（和 TemplateRepo.insert 同一做法）。
   * 等锁超时不算（照常抛出）。
   */
  long insert(String category, String email, long staffId, LocalDateTime now) {
    try {
      return doInsert(category, email, staffId, now);
    } catch (DuplicateKeyException e) {
      return -1;
    } catch (PessimisticLockingFailureException e) {
      if (mysqlError(e) == DEADLOCK) return -1;
      throw e;
    }
  }

  static final int DEADLOCK = 1213;

  static int mysqlError(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof java.sql.SQLException s) return s.getErrorCode();
    return 0;
  }

  private long doInsert(String category, String email, long staffId, LocalDateTime now) {
    var keys = new GeneratedKeyHolder();
    jdbc.update(con -> {
      var ps = con.prepareStatement("INSERT INTO alert_recipient (category, email, test_mail_id, created_by, created_at) VALUES (?,?,NULL,?,?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, category);
      ps.setString(2, email);
      ps.setLong(3, staffId);
      ps.setObject(4, now);
      return ps;
    }, keys);
    Number id = keys.getKey();
    if (id == null) throw new IllegalStateException("alert_recipient 没有返回新行的 id");
    return id.longValue();
  }

  void setTestMail(long id, long mailId) {
    jdbc.update("UPDATE alert_recipient SET test_mail_id = ? WHERE id = ?", mailId, id);
  }

  int delete(long id) {
    return jdbc.update("DELETE FROM alert_recipient WHERE id = ?", id);
  }

  /** 这一类现在的邮箱（按 id 排；添加时取"改之前的收件人"用，和插入在同一事务里） */
  List<String> emailsOf(String category) {
    return jdbc.queryForList("SELECT a.email FROM alert_recipient a WHERE a.category = ? ORDER BY a.id", String.class, category);
  }

  /** JDBC 驱动对 BIGINT UNSIGNED 可能给 Long 也可能给 BigInteger，统一成 Long */
  private static Long longOf(Object v) {
    return v == null ? null : ((Number) v).longValue();
  }
}
