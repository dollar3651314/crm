package app.crm.customer.internal;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 门户「消息」页（说明书 32 的 TZ-1、TZ-8；原型 外部门户 messages；crm-proto-gap#1 第 2 项）：客户自己的站内信（{@code customer_notice}）。
 * <ul>
 *   <li>列表：最新在前，最多 {@link #MAX} 条（1.0 不分页，见《项目索引》第 9 节）；每条只回标题、正文（按门户语言，前端挑）、时间、是否未读——不回 id、事件码（C162）。</li>
 *   <li>未读数：给导航红点、首页"去看消息"。</li>
 *   <li>标已读：打开消息页后把"截至页面上最新那条"之前的都标已读（之后新到的不受影响）；只增不删（TZ-8）。</li>
 * </ul>
 * 只读写自己的行（customer_id = 当前门户会话的客户）；标已读是单表条件更新，不锁客户行、不和资金流程抢锁。
 */
@Service
public class CustomerNoticeService {
  /** 一次最多回多少条 */
  public static final int MAX = 200;

  private final JdbcTemplate jdbc;
  private final Clock clock;

  public CustomerNoticeService(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public Map<String, Object> list(long customerId) {
    List<Map<String, Object>> items = new ArrayList<>();
    jdbc.query(inboxSql("LIST"),
        rs -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("titleZh", rs.getString("title_zh"));
          m.put("titleEn", rs.getString("title_en"));
          m.put("bodyZh", rs.getString("body_zh"));
          m.put("bodyEn", rs.getString("body_en"));
          m.put("createdAt", rs.getObject("created_at", LocalDateTime.class));
          m.put("unread", rs.getObject("read_at") == null);
          items.add(m);
        }, customerId);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("items", items);
    out.put("unread", unread(customerId));
    out.put("max", MAX);
    return out;
  }

  public long unread(long customerId) {
    Long n = jdbc.queryForObject(inboxSql("UNREAD"), Long.class, customerId);
    return n == null ? 0 : n;
  }

  /** 把 upTo（含）之前的未读标已读；upTo 为空就是全部。返回标了几条 */
  public int markRead(long customerId, LocalDateTime upTo) {
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    if (upTo == null) return jdbc.update(inboxSql("READ_ALL"), now, customerId);
    return jdbc.update(inboxSql("READ_UP_TO"), now, customerId, upTo);
  }

  /**
   * 这个类碰 customer_notice 的 SQL 都在这里（IbNoticeNoLeakTest 的 WRITERS 按"文件 + 一个方法名"登记读写路子）：只读自己的行、只改 read_at，不写标题正文。
   */
  private static String inboxSql(String op) {
    return switch (op) {
      case "LIST" -> "SELECT title_zh, title_en, body_zh, body_en, created_at, read_at FROM customer_notice WHERE customer_id = ? ORDER BY id DESC LIMIT " + MAX;
      case "UNREAD" -> "SELECT COUNT(*) FROM customer_notice WHERE customer_id = ? AND read_at IS NULL";
      case "READ_ALL" -> "UPDATE customer_notice SET read_at = ? WHERE customer_id = ? AND read_at IS NULL";
      case "READ_UP_TO" -> "UPDATE customer_notice SET read_at = ? WHERE customer_id = ? AND read_at IS NULL AND created_at <= ?";
      default -> throw new IllegalArgumentException(op);
    };
  }
}
