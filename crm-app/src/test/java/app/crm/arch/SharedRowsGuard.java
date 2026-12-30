package app.crm.arch;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 机器检查：测试类跑完，共用表要和开始时一样（问题索引"往共用表插数据的用例没删干净"第 3 次，C165 改成机器检查）。
 *
 * <p>共用表 = 产品、用户组、账号类型、提醒收件人、系统参数这类"字典 / 配置"表：别的用例会按整表数行数（MtSyncDbTest 数 mt_symbol、mt_group），
 * 或者照里面的值算（系统参数、提醒收件人），一个用例插了不删、改了不改回，别的用例就按跑的先后时红时绿（PR #90、#90 审查后、B6-8 三次）。
 *
 * <p>做法：每个测试类开始前按主键记下这几张表的每一行（整行内容），类结束后再取一次，比出
 * <ul>
 *   <li>多出来的行（插了没删）、</li>
 *   <li>内容变了的行（改了没改回）、</li>
 *   <li>少了的行（删了别人的行）。</li>
 * </ul>
 * 有一样就让这个测试类红，报出表名和主键。全局生效（{@code META-INF/services} 自动注册，{@code junit-platform.properties} 打开自动注册），
 * 用例不用写任何东西；没有豁免名单——要动共用表的用例自己在 {@code @AfterEach} / {@code @AfterAll} 改回去；被测代码自己往共用表写、
 * 用例拿不到主键的（同步按 MT5 目录建组、建产品，按名字建组，整表清掉重插提醒收件人）标 {@link RestoresSharedRows}，类结束时按开始时的快照改回，
 * 改回之后这里照样再核一次。
 * <p>不比 {@link #META_COLUMNS}（updated_at、updated_by、synced_at）：开关切回原值、同步刷新时刻，值是对的，只是"谁、什么时候改的"变了；
 * {@link #TABLE_META_COLUMNS} 另有 sys_param.version（写过几次的计数，同理）。
 * <p>{@code review_scope}（返佣在审登记）不在名单里：它是业务单据表，每条按审批单、IB 写，别的用例都按自己的 IB / 单号查，没有按整表数的
 * （RebatePermissionTest 只比同一个用例前后的差）；9 个返佣用例类都留行，这次没收（主会话定）。
 *
 * <p>直接用 JDBC 连测试库（地址、账号和 {@code application-test.yml} 同一组环境变量、同样的默认值），不经 Spring：类结束时上下文可能已被
 * {@code @DirtiesContext} 关掉。连不上库（只跑纯单元测试、没起 MySQL）或者表还没建（第一个起上下文的类之前还没跑迁移）时这个类不核，
 * CI 的 backend job 一定有库（{@link SharedRowsGuardTest} 核对：设了 CRM_DB_URL 就必须取得到快照；三种情况都能报出来）。
 */
public class SharedRowsGuard implements BeforeAllCallback, AfterAllCallback {
  /** 共用表（字典 / 配置）。加表：确认别的用例会按整表数或照值算、而且用例里有人写它 */
  static final List<String> TABLES = List.of("mt_symbol", "mt_group", "mt_account_type", "alert_recipient", "sys_param", "admin_ip_allow");

  /** 只记"谁、什么时候改的"的列不比：值改回去了、只是这几列变了不算没改回（同步会刷新 synced_at，开关切回去 updated_at 也会变） */
  static final java.util.Set<String> META_COLUMNS = java.util.Set.of("updated_at", "updated_by", "synced_at");

  /**
   * 只对某张表不比的列：sys_param.version（V70，crm-sysparam-fix#1）是"写过几次"的计数，和 updated_at 一样只记改的动作——
   * 开关切回原值时 param_value 回到原样、version 照样加 1。param_value 照比，改了没改回照样红。
   */
  static final Map<String, java.util.Set<String>> TABLE_META_COLUMNS = Map.of("sys_param", java.util.Set.of("version"));

  private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(SharedRowsGuard.class);

  /** 一张表的快照：主键 → 整行内容 */
  record Snapshot(Map<String, Map<String, String>> tables) {}

  @Override
  public void beforeAll(ExtensionContext context) {
    if (context.getTestClass().map(c -> c == SharedRowsGuardTest.class).orElse(false)) return;
    Snapshot s = take();
    if (s != null) context.getStore(NS).put("before", s);
  }

  @Override
  public void afterAll(ExtensionContext context) {
    Snapshot before = context.getStore(NS).get("before", Snapshot.class);
    if (before == null) return;
    Snapshot after = take();
    if (after == null) return;
    List<String> problems = diff(before, after);
    if (!problems.isEmpty()) {
      throw new AssertionError("测试类 " + context.getRequiredTestClass().getSimpleName() + " 跑完，共用表和开始时不一样（别的用例会按整表数行数或照值算，"
          + "跑的先后不同就时红时绿）：\n  " + String.join("\n  ", problems)
          + "\n自己插的行在 @AfterEach / @AfterAll 删掉，改过的值改回去（arch/SharedRowsGuard）");
    }
  }

  /** 比两次快照，返回问题清单（表名 + 主键 + 多了 / 变了 / 少了） */
  static List<String> diff(Snapshot before, Snapshot after) {
    List<String> out = new ArrayList<>();
    for (String t : TABLES) {
      Map<String, String> b = before.tables().get(t);
      Map<String, String> a = after.tables().get(t);
      if (b == null || a == null) continue;
      for (var e : a.entrySet()) {
        if (!b.containsKey(e.getKey())) out.add(t + " 多了一行（插了没删）：" + e.getKey());
        else if (!Objects.equals(b.get(e.getKey()), e.getValue())) out.add(t + " 这一行内容变了（改了没改回）：" + e.getKey() + "（" + changed(b.get(e.getKey()), e.getValue()) + "）");
      }
      for (String k : b.keySet()) if (!a.containsKey(k)) out.add(t + " 少了一行（删了不是自己插的行）：" + k);
    }
    return out;
  }

  /** 整行内容（列=值，用 \u0001 隔开）比出哪几列变了，写成"列：旧 → 新" */
  static String changed(String before, String after) {
    Map<String, String> b = cols(before);
    Map<String, String> a = cols(after);
    List<String> out = new ArrayList<>();
    for (var e : a.entrySet()) if (!Objects.equals(b.get(e.getKey()), e.getValue())) out.add(e.getKey() + "：" + b.get(e.getKey()) + " → " + e.getValue());
    return String.join("；", out);
  }

  private static Map<String, String> cols(String row) {
    Map<String, String> m = new LinkedHashMap<>();
    for (String part : row.split("\u0001")) {
      int i = part.indexOf('=');
      if (i > 0) m.put(part.substring(0, i), part.substring(i + 1));
    }
    return m;
  }

  /** 取一次快照；连不上库或表还没建返回 null（这个类不核） */
  static Snapshot take() {
    try (Connection c = connect()) {
      Map<String, Map<String, String>> out = new LinkedHashMap<>();
      for (String t : TABLES) out.put(t, rows(c, t));
      return new Snapshot(out);
    } catch (SQLException e) {
      return null;
    }
  }

  /** 连测试库：地址、账号和 application-test.yml 同一组环境变量、同样的默认值 */
  static Connection connect() throws SQLException {
    String url = env("CRM_DB_URL", "jdbc:mysql://127.0.0.1:3306/crm_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&connectionTimeZone=UTC");
    return DriverManager.getConnection(url, env("CRM_DB_USER", "crm_app"), env("CRM_DB_PASSWORD", ""));
  }

  /** 主键列（按顺序）；表没有主键或还没建时抛错 */
  static List<String> primaryKey(Connection c, String table) throws SQLException {
    List<String> pk = new ArrayList<>();
    try (var ps = c.prepareStatement("SELECT column_name FROM information_schema.key_column_usage WHERE table_schema = DATABASE() AND table_name = ?"
        + " AND constraint_name = 'PRIMARY' ORDER BY ordinal_position")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) pk.add(rs.getString(1));
      }
    }
    if (pk.isEmpty()) throw new SQLException("表 " + table + " 没有主键或还没建");
    return pk;
  }

  private static Map<String, String> rows(Connection c, String table) throws SQLException {
    List<String> pk = primaryKey(c, table);
    Map<String, String> out = new TreeMap<>();
    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
      int n = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        StringBuilder key = new StringBuilder();
        for (String k : pk) key.append(key.isEmpty() ? "" : ",").append(k).append('=').append(rs.getString(k));
        StringBuilder row = new StringBuilder();
        for (int i = 1; i <= n; i++) {
          String col = rs.getMetaData().getColumnName(i);
          String lc = col.toLowerCase(java.util.Locale.ROOT);
          if (!META_COLUMNS.contains(lc) && !TABLE_META_COLUMNS.getOrDefault(table, java.util.Set.of()).contains(lc)) row.append(col).append('=').append(rs.getString(i)).append('\u0001');
        }
        out.put(key.toString(), row.toString());
      }
    }
    return out;
  }

  private static String env(String name, String fallback) {
    String v = System.getenv(name);
    return v == null || v.isEmpty() ? fallback : v;
  }
}
