package app.crm.notify.internal;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 通知模板表 {@code notify_template}（V6；只增）。读"当前版本"一律一条 SQL 取中英两行（D3 方案 K7：发信时另一人正在保存，
 * 分两次查会拿到新中文 + 旧英文；一条语句读的是同一个快照）。不加锁读（D3 不加新的加锁读）。
 */
@Repository
public class TemplateRepo {
  private final JdbcTemplate jdbc;

  public TemplateRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Row(String key, String lang, int version, String subject, String body, String byType, Long byId, String byName, LocalDateTime at) {}

  private static final String COLS = "t.template_key, t.lang, t.version, t.subject, t.body, t.created_by_type, t.created_by_id, s.name, t.created_at";

  private static Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
    long by = rs.getLong(7);
    return new Row(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.wasNull() ? null : by, rs.getString(8),
        rs.getObject(9, LocalDateTime.class));
  }

  /** 一个模板键当前版本的中英两行（lang → 行）；没有返回空表 */
  public Map<String, Row> current(String key) {
    Map<String, Row> out = new LinkedHashMap<>();
    jdbc.query("SELECT " + COLS + " FROM notify_template t LEFT JOIN staff s ON s.id = t.created_by_id"
        + " WHERE t.template_key = ? AND t.version = (SELECT MAX(m.version) FROM notify_template m WHERE m.template_key = ?) ORDER BY t.lang DESC",
        rs -> {
          Row r = row(rs);
          out.put(r.lang(), r);
        }, key, key);
    return out;
  }

  /** 全部模板键当前版本的行（列表页用；一条 SQL） */
  public List<Row> allCurrent() {
    return jdbc.query("SELECT " + COLS + " FROM notify_template t LEFT JOIN staff s ON s.id = t.created_by_id"
        + " JOIN (SELECT template_key, MAX(version) v FROM notify_template GROUP BY template_key) m ON m.template_key = t.template_key AND m.v = t.version"
        + " ORDER BY t.template_key, t.lang DESC", (rs, i) -> row(rs));
  }

  /**
   * 插一行新版本；同一 (键, 语言, 版本) 已有（别人刚保存过）返回 false。
   * 三方同时插同一个唯一键时（例如 K1 测试的闸门 + 两个保存），InnoDB 等唯一键的两方都先拿共享锁、再要排它锁，其中一方会被判死锁、整个事务已回滚：
   * 那也是"别人在同时保存同一版"，同样返回 false（调用方回 409 TEMPLATE_CHANGED），不让它变成笼统的 409 STATE_CHANGED。等锁超时不算（照常抛出）。
   */
  public boolean insert(String key, String lang, int version, String subject, String body, long staffId, LocalDateTime at) {
    try {
      jdbc.update("INSERT INTO notify_template (template_key, lang, version, subject, body, created_by_type, created_by_id, created_at) VALUES (?,?,?,?,?, 'STAFF', ?, ?)",
          key, lang, version, subject, body, staffId, at);
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    } catch (PessimisticLockingFailureException e) {
      // 只有死锁（1213）才是"别人在同时保存"；等锁超时（1205）不一定有人保存成功，照常抛出去，不当成 409 TEMPLATE_CHANGED（PR #19 测试审查 🟢4）
      if (mysqlError(e) == DEADLOCK) return false;
      throw e;
    }
  }

  /** MySQL 的死锁错误码 */
  static final int DEADLOCK = 1213;

  /** 异常链里第一个 SQLException 的错误码，没有返回 0 */
  static int mysqlError(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof SQLException s) return s.getErrorCode();
    return 0;
  }
}
