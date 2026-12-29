package app.crm.alert.internal;

import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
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
  /** 某一类的收件地址（按 id，普通读；发提醒邮件用） */
  List<String> emailsOf(String category) {
    return jdbc.queryForList("SELECT a.email FROM alert_recipient a WHERE a.category = ? ORDER BY a.id", String.class, category);
  }

  List<String> filledCategories() {
    return jdbc.queryForList("SELECT DISTINCT a.category FROM alert_recipient a", String.class);
  }

  /**
   * 锁一类的那一句：FORCE INDEX 钉死走 idx_alert_recipient_cat (category, id)（crm-flaky-alert#1）。不钉的话优化器按统计信息在
   * uk_alert_recipient（覆盖索引 + filesort，小表时）和 idx_alert_recipient_cat（一类行多时）之间换；统计信息在两个并发事务之间刚好重算，
   * 两个删除就各走一条索引：先拿到主键行的那个删除要给另一条索引上的记录打删除标记，那条记录被对方锁着，对方又在等主键行 → 死锁，
   * 被选中回滚的那个回 409 STATE_CHANGED 而不是 LAST_ONE（本机按线程指定不同索引 20 轮复现 11 次；钉死后两个事务锁的顺序一样，只排队不死锁）。
   */
  static final String LOCK_CATEGORY_SQL = "SELECT a.id, a.email FROM alert_recipient a FORCE INDEX (idx_alert_recipient_cat) WHERE a.category = ?"
      + " ORDER BY a.id FOR UPDATE OF a";

  /** 锁住一类的全部行（按 id 排）：并发删到最后一个时排队，后到的看到锁住时的行数（AC-08-56）；添加时取"改之前的收件人"（PR #26 联合审查 🟡4）。不能用普通 SELECT / COUNT(*)（读的是事务快照） */
  List<Locked> lockCategory(String category) {
    return jdbc.query(LOCK_CATEGORY_SQL, (rs, i) -> new Locked(rs.getLong("id"), rs.getString("email")), category);
  }

  /** 锁住一行（重发测试邮件：同一行同时点两次只发一封） */
  Row lockOne(long id) {
    List<Long> l = jdbc.queryForList("SELECT a.id FROM alert_recipient a WHERE a.id = ? FOR UPDATE OF a", Long.class, id);
    return l.isEmpty() ? null : byId(id);
  }

  /**
   * 插一行，返回 id；同一类里已有这个邮箱（别人刚加了同一个、还没提交时锁这一类锁不到它）返回 -1。
   * 死锁、等锁超时照常抛出：添加由 {@code AlertRecipientService.withDeadlockRetry} 整个事务重来（PR #26 联合审查 🟡4 以前死锁也算"重复"，
   * 两个人同时往空的一类加两个不同的邮箱会被误报成"已经在这一类里了"）。
   */
  long insert(String category, String email, long staffId, LocalDateTime now) {
    try {
      return doInsert(category, email, staffId, now);
    } catch (DuplicateKeyException e) {
      return -1;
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

  /** JDBC 驱动对 BIGINT UNSIGNED 可能给 Long 也可能给 BigInteger，统一成 Long */
  private static Long longOf(Object v) {
    return v == null ? null : ((Number) v).longValue();
  }
}
