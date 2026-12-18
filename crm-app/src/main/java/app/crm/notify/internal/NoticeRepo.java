package app.crm.notify.internal;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 站内信的表（V5 的 staff_notice、notice_read，只增）。都是普通读和插入，不加锁读（锁顺序见项目地图：站内信在审批事务的最后、只插入）。
 */
@Repository
public class NoticeRepo {
  /** 一条站内信（列表里的一行） */
  public record Row(long id, String type, String eventCode, String paramsJson, String objectType, String objectId, LocalDateTime createdAt,
      LocalDateTime readAt) {}

  /** 列表的筛选：都是可空；read = true 只看已读、false 只看未读 */
  public record Filter(String type, Boolean read, String like, LocalDateTime fromUtc, LocalDateTime toUtc) {}

  private final JdbcTemplate jdbc;

  public NoticeRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * 写一条站内信；同一个 source_key 已经有了（同一事件同一人已经发过：重放、补发）返回 false，<b>不算错</b>（PR #18 测试审查 🟡1：原来回 500）。
   * 不用 INSERT IGNORE（会把别的错误也吞成警告，例如字段超长被截断）；也不用 ON DUPLICATE KEY UPDATE（会触发拦改的触发器、运行账号也没有 UPDATE）。
   * 唯一键冲突在 MySQL 里只回滚这一条语句，所在的审批事务照常继续、照常提交。别的错误照常抛出，整个审批事务回滚。
   */
  public boolean insert(long to, String type, String eventCode, String paramsJson, String objectType, String objectId, String sourceKey, LocalDateTime now) {
    try {
      jdbc.update("INSERT INTO staff_notice (recipient_staff_id, type, event_code, params_json, object_type, object_id, source_key, created_at)"
          + " VALUES (?,?,?,?,?,?,?,?)", to, type, eventCode, paramsJson, objectType, objectId, sourceKey, Timestamp.valueOf(now));
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /** 关键字搜的参数（单号、类型中英文名、驳回原因；PR #18 产品审查 🟡5）：只搜这几个值，不搜参数 JSON 原文（键名、结果代码不算） */
  static final List<String> SEARCHED = List.of("no", "typeZh", "typeEn", "reason");

  /** WHERE 子句和参数：只看自己的、时间范围、类型、已读未读、关键字（只搜 {@link #SEARCHED} 这几个参数的值） */
  private static String where(long staffId, Filter f, List<Object> args) {
    StringBuilder w = new StringBuilder(" WHERE n.recipient_staff_id = ? AND n.created_at >= ? AND n.created_at < ?");
    args.add(staffId);
    args.add(Timestamp.valueOf(f.fromUtc()));
    args.add(Timestamp.valueOf(f.toUtc()));
    if (f.type() != null) {
      w.append(" AND n.type = ?");
      args.add(f.type());
    }
    if (f.read() != null) w.append(f.read() ? " AND r.notice_id IS NOT NULL" : " AND r.notice_id IS NULL");
    if (f.like() != null) {
      w.append(" AND (");
      for (int i = 0; i < SEARCHED.size(); i++) {
        if (i > 0) w.append(" OR ");
        // 键名是这里写死的常量，不来自请求；转成 utf8mb4 默认排序规则再比（英文不分大小写）
        w.append("CAST(JSON_UNQUOTE(JSON_EXTRACT(n.params_json, '$.").append(SEARCHED.get(i)).append("')) AS CHAR CHARACTER SET utf8mb4) LIKE ?")
            .append(app.crm.common.web.Like.ESCAPE);
        args.add(f.like());
      }
      w.append(")");
    }
    return w.toString();
  }

  /** 游标翻页的列（时间列必须是 DATETIME(3)，见 Paging.CursorCols） */
  public static final app.crm.common.web.Paging.CursorCols CURSOR = new app.crm.common.web.Paging.CursorCols("staff_notice", "n", "created_at", "id");

  private static final String FROM = " FROM staff_notice n LEFT JOIN notice_read r ON r.staff_id = n.recipient_staff_id AND r.notice_id = n.id";

  /** 一页（游标翻页，见 {@link app.crm.common.web.Paging}）：取 p.fetch() 行，多出来的一行说明还有下一页 */
  public List<Row> page(long staffId, Filter f, boolean asc, app.crm.common.web.Paging p) {
    List<Object> args = new ArrayList<>();
    String w = where(staffId, f, args) + p.keyset(CURSOR, asc, args);
    args.add(p.fetch());
    String dir = asc ? "ASC" : "DESC";
    return jdbc.query("SELECT n.id, n.type, n.event_code, n.params_json, n.object_type, n.object_id, n.created_at, r.read_at" + FROM + w
        + " ORDER BY n.created_at " + dir + ", n.id " + dir + " LIMIT ?",
        (rs, i) -> new Row(rs.getLong("id"), rs.getString("type"), rs.getString("event_code"), rs.getString("params_json"), rs.getString("object_type"),
            rs.getString("object_id"), rs.getTimestamp("created_at").toLocalDateTime(),
            rs.getTimestamp("read_at") == null ? null : rs.getTimestamp("read_at").toLocalDateTime()), args.toArray());
  }

  /** 统计卡（按筛选后的全部结果算，LB-3）：全部、未读、今天 */
  public Map<String, Object> stats(long staffId, Filter f, LocalDateTime todayStartUtc) {
    List<Object> args = new ArrayList<>();
    args.add(Timestamp.valueOf(todayStartUtc));
    String w = where(staffId, f, args);
    return jdbc.queryForObject("SELECT COUNT(*) AS total, COALESCE(SUM(r.notice_id IS NULL), 0) AS unread, COALESCE(SUM(n.created_at >= ?), 0) AS today"
        + FROM + w, (rs, i) -> Map.<String, Object>of("all", rs.getLong("total"), "unread", rs.getLong("unread"), "today", rs.getLong("today")), args.toArray());
  }

  /** 角标：全部未读（不限时间） */
  public long unread(long staffId) {
    Long n = jdbc.queryForObject("SELECT COUNT(*)" + FROM + " WHERE n.recipient_staff_id = ? AND r.notice_id IS NULL", Long.class, staffId);
    return n == null ? 0 : n;
  }

  /** 收件人（不存在 null） */
  public Long recipientOf(long id) {
    List<Long> l = jdbc.queryForList("SELECT recipient_staff_id FROM staff_notice WHERE id = ?", Long.class, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 标一条已读；已经读过（主键重复）不算错，返回 false */
  public boolean markRead(long staffId, long noticeId, LocalDateTime now) {
    try {
      jdbc.update("INSERT INTO notice_read (staff_id, notice_id, read_at) VALUES (?,?,?)", staffId, noticeId, Timestamp.valueOf(now));
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /** 这一刻（一致性读）还没读的 id */
  public List<Long> unreadIds(long staffId) {
    return jdbc.queryForList("SELECT n.id" + FROM + " WHERE n.recipient_staff_id = ? AND r.notice_id IS NULL ORDER BY n.id", Long.class, staffId);
  }

  /**
   * 批量标已读：每 200 条一条多行 INSERT；碰上别的请求刚标过的（主键重复，整条语句不生效、事务还在）就这一批逐条插。
   * 不用 INSERT…SELECT：在可重复读下它会给源表扫到的行加锁，和正在写站内信的审批事务互等（D3 方案锁顺序第 3 条）。
   */
  public int markAll(long staffId, List<Long> ids, LocalDateTime now) {
    int n = 0;
    Timestamp at = Timestamp.valueOf(now);
    for (int i = 0; i < ids.size(); i += 200) {
      List<Long> part = ids.subList(i, Math.min(ids.size(), i + 200));
      List<Object> args = new ArrayList<>();
      StringBuilder sql = new StringBuilder("INSERT INTO notice_read (staff_id, notice_id, read_at) VALUES ");
      for (int k = 0; k < part.size(); k++) {
        sql.append(k == 0 ? "(?,?,?)" : ",(?,?,?)");
        args.add(staffId);
        args.add(part.get(k));
        args.add(at);
      }
      try {
        n += jdbc.update(sql.toString(), args.toArray());
      } catch (DuplicateKeyException e) {
        for (Long id : part) if (markRead(staffId, id, now)) n++;
      }
    }
    return n;
  }
}
