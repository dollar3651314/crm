package app.crm.common.monitor;

import app.crm.common.time.ClockConfig;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 监控计数（第 6 批 B6-7，技术方案 13.7；表 {@code monitor_count}，V50）：按（种类、UTC 整点小时）累加。
 * 放在 common 里，是因为记数的地方分在好几个模块（TopUP 回调验签在 payment，限流 429 在统一错误处理），判阈值的是 monitor 模块。
 * <ul>
 *   <li>{@link #hit}：一句 {@code INSERT … ON DUPLICATE KEY UPDATE n = n + 1}，不先读再写，多实例同时记也不丢；记失败只记日志，不连累调用方。</li>
 *   <li>{@link #once}：这一小时这件事的"提醒名额"：插 {@code GATE:} 开头的一行，插进去返回 true，撞主键（同一小时已经有人拿过）返回 false。
 *       两个实例同时判同一件事只有一个拿到（问题索引 B178：不先 COUNT 再 INSERT）。</li>
 *   <li>{@link #hitLater}：请求线程上记数（限流 429）只在内存里加，不等数据库（#113 审查 🟡4，问题索引"请求线程里不等待"第 2 次）；
 *       {@link #flush} 把攒下的一次写进库（{@link MonitorCountsFlushJob} 每分钟、运行监控判限流前、应用停止前各调一次）。</li>
 * </ul>
 * 在调用方事务外用（自动提交）：撞主键时 MySQL 只回滚这一句。
 */
@Component
public class MonitorCounts {
  private static final Logger log = LoggerFactory.getLogger(MonitorCounts.class);
  /** 种类最长多少个字符（表里 VARCHAR(96)） */
  public static final int KIND_MAX = 96;
  /** TopUP 回调验签失败（TopUpCallbackService 记） */
  public static final String TOPUP_SIG_FAIL = "TOPUP_SIG_FAIL";
  /** 验证码、登录被限流（429）拦下：全站合计 / 按 IP / 按网段（IPv4 /24、IPv6 /48）（ApiExceptionHandler 记） */
  public static final String RL429 = "RL429";
  public static final String RL429_IP = "RL429:IP:";
  public static final String RL429_NET = "RL429:NET:";
  /** 注册按来源地址到了上限被拒（429 REGISTER_IP_LIMITED，PortalRegisterIpLimit 记；crm-a-batch#1#9）：按网段（同上）/ 按限数的地址（IPv4 一个、IPv6 /64） */
  public static final String REG_IP_NET = "REGIP:NET:";
  public static final String REG_IP = "REGIP:IP:";
  /** 提醒名额那一行的前缀 */
  public static final String GATE = "GATE:";

  private final JdbcTemplate jdbc;
  private final Clock clock;
  /** 还没写进库的计数：（种类、整点）→ 次数；加和取走都经 ConcurrentHashMap 的按键原子操作，取走时不会丢正在加的那一次 */
  private final java.util.concurrent.ConcurrentHashMap<Pending, Long> pending = new java.util.concurrent.ConcurrentHashMap<>();

  private record Pending(String kind, LocalDateTime hourUtc) {}

  public MonitorCounts(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** 现在所在的 UTC 整点 */
  public LocalDateTime hourNow() {
    return ClockConfig.utc(clock).truncatedTo(ChronoUnit.HOURS);
  }

  /** 记一次（这一小时）；失败只记日志 */
  public void hit(String kind) {
    try {
      jdbc.update("INSERT INTO monitor_count (kind, hour_utc, n) VALUES (?, ?, 1) ON DUPLICATE KEY UPDATE n = n + 1", cut(kind), hourNow());
    } catch (DataAccessException e) {
      log.warn("监控计数没记上（{}）：{}", kind, e.getClass().getName());
    }
  }

  /** 请求线程上记一次（这一小时）：只在内存里加，不碰数据库；{@link #flush} 才写进库 */
  public void hitLater(String kind) {
    pending.merge(new Pending(cut(kind), hourNow()), 1L, Long::sum);
  }

  /** 同一小时同一个汇总键（例如某个 /48）下最多记几个不同的细键（/64、IPv4 单个地址）；超了只记汇总键（#113 复审 🟡A） */
  public static final int MAX_CHILDREN_PER_PARENT = 16;
  /** 同一小时最多记几个不同的汇总键；超了这一请求只记全站合计（#113 复审 🟡A：换 /48 也不能让行数无限涨） */
  public static final int MAX_PARENTS_PER_HOUR = 2000;

  private final java.util.concurrent.ConcurrentHashMap<LocalDateTime, java.util.Map<String, java.util.Set<String>>> children = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 请求线程上记一次"汇总键 + 细键"（例如 429 的网段和 IP）：只在内存里加。同一小时一个汇总键下最多 {@link #MAX_CHILDREN_PER_PARENT} 个不同的细键，
   * 已经记过的细键照加，新的超了上限就只记汇总键；不同汇总键最多 {@link #MAX_PARENTS_PER_HOUR} 个，超了两个都不记。
   * 这样在一个 /48 里不停换 /64 的人，内存里的待写计数和 {@code monitor_count} 的行数都有上限（ClientIp 汇总层"超了就不再建 /64 键"的同一个意思）。
   * 返回细键记上没有。
   */
  public boolean hitLaterUnder(String parentKind, String childKind) {
    LocalDateTime hour = hourNow();
    java.util.Map<String, java.util.Set<String>> byParent = children.computeIfAbsent(hour, h -> new java.util.HashMap<>());
    boolean parentOk;
    boolean childOk;
    synchronized (byParent) {
      java.util.Set<String> kids = byParent.get(parentKind);
      if (kids == null && byParent.size() >= MAX_PARENTS_PER_HOUR) {
        parentOk = false;
        childOk = false;
      } else {
        if (kids == null) byParent.put(parentKind, kids = new java.util.HashSet<>());
        parentOk = true;
        childOk = kids.contains(childKind) || (kids.size() < MAX_CHILDREN_PER_PARENT && kids.add(childKind));
      }
    }
    if (parentOk) hitLater(parentKind);
    if (childOk) hitLater(childKind);
    return childOk;
  }

  /** 把内存里攒下的计数写进库（每个（种类、整点）一句 upsert），返回写了几行；写失败的加回内存、下次再写 */
  public int flush() {
    // 过去的小时不会再记细键了：丢掉它们的去重集合
    LocalDateTime hour = hourNow();
    children.keySet().removeIf(h -> h.isBefore(hour));
    int rows = 0;
    for (Pending k : new java.util.ArrayList<>(pending.keySet())) {
      Long n = pending.remove(k);
      if (n == null || n == 0) continue;
      try {
        jdbc.update("INSERT INTO monitor_count (kind, hour_utc, n) VALUES (?, ?, ?) AS v ON DUPLICATE KEY UPDATE n = monitor_count.n + v.n", k.kind(), k.hourUtc(), n);
        rows++;
      } catch (DataAccessException e) {
        pending.merge(k, n, Long::sum);
        log.warn("监控计数没写进库（{}，下次再写）：{}", k.kind(), e.getClass().getName());
      }
    }
    return rows;
  }

  /** 应用停止前把攒下的写进库（尽力而为） */
  @jakarta.annotation.PreDestroy
  void flushOnStop() {
    try {
      flush();
    } catch (RuntimeException e) {
      log.warn("停止前监控计数没写完：{}", e.toString());
    }
  }

  /** 这一种这一小时记了几次 */
  public long count(String kind, LocalDateTime hourUtc) {
    return jdbc.query("SELECT n FROM monitor_count WHERE kind = ? AND hour_utc = ?", rs -> rs.next() ? rs.getLong(1) : 0L, cut(kind), hourUtc);
  }

  /** 这一小时、以 prefix 开头的种类里次数 ≥ min 的（种类 → 次数，按次数从多到少，最多 limit 个） */
  public Map<String, Long> atLeast(String prefix, LocalDateTime hourUtc, long min, int limit) {
    Map<String, Long> out = new LinkedHashMap<>();
    jdbc.query("SELECT kind, n FROM monitor_count WHERE hour_utc = ? AND kind LIKE ? AND n >= ? ORDER BY n DESC, kind LIMIT " + Math.max(1, limit),
        rs -> {
          out.put(rs.getString(1), rs.getLong(2));
        }, hourUtc, like(prefix) + "%", min);
    return out;
  }

  /** 这一小时这件事的提醒名额：拿到返回 true；同一小时已经被拿过返回 false */
  public boolean once(String key) {
    return once(key, hourNow());
  }

  /** 指定"格子"的名额（例如按服务器日只一次的，格子取那天的 00:00）：拿到返回 true；已经被拿过返回 false */
  public boolean once(String key, LocalDateTime slot) {
    try {
      jdbc.update("INSERT INTO monitor_count (kind, hour_utc, n) VALUES (?, ?, 1)", cut(GATE + key), slot);
      return true;
    } catch (DuplicateKeyException e) {
      return false;
    }
  }

  /** 删 hourUtc 之前的行，返回删了几行 */
  public int purgeBefore(LocalDateTime hourUtc) {
    return jdbc.update("DELETE FROM monitor_count WHERE hour_utc < ?", hourUtc);
  }

  private static String cut(String kind) {
    if (kind == null || kind.isBlank()) throw new IllegalArgumentException("种类必填");
    return kind.length() <= KIND_MAX ? kind : kind.substring(0, KIND_MAX);
  }

  private static String like(String s) {
    return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }
}
