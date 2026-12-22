package app.crm.arch;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 测试类本来就要改共用表（同步用例按 MT5 目录建组、建产品；改提醒收件人、系统参数的用例），类结束时把这几张表原样改回开始时的样子：
 * 开始前记下整行（含 updated_at 这类列），结束后删掉多出来的行、把改过的行逐列改回、把删掉的行插回去。
 *
 * <p>只管写在注解里的表，而且必须是 {@link SharedRowsGuard#TABLES} 里的；改回之后 {@link SharedRowsGuard} 照样再核一次（它最后跑）。
 * 能用 {@code @AfterEach} 删自己那几行的用例优先自己删；这个注解给"被测代码自己往共用表写、用例拿不到主键"的（同步、按名字建组）用。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@Inherited
@ExtendWith(RestoresSharedRows.Restore.class)
public @interface RestoresSharedRows {
  /** 要改回的共用表 */
  String[] value();

  class Restore implements BeforeAllCallback, AfterAllCallback {
    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(Restore.class);

    record Table(String name, List<String> pk, List<String> cols, Map<List<String>, List<String>> rows) {}

    @Override
    public void beforeAll(ExtensionContext context) throws SQLException {
      String[] tables = context.getRequiredTestClass().getAnnotation(RestoresSharedRows.class).value();
      for (String t : tables) {
        if (!SharedRowsGuard.TABLES.contains(t)) throw new IllegalArgumentException("@RestoresSharedRows 只管 SharedRowsGuard.TABLES 里的共用表：" + t);
      }
      try (Connection c = SharedRowsGuard.connect()) {
        List<Table> snap = new ArrayList<>();
        for (String t : tables) snap.add(read(c, t));
        context.getStore(NS).put("snap", snap);
      } catch (SQLException e) {
        // 连不上库或表还没建（第一个起上下文的类之前还没跑迁移）：不改回，SharedRowsGuard 这时也不核
      }
    }

    @Override
    @SuppressWarnings("unchecked")
    public void afterAll(ExtensionContext context) throws SQLException {
      List<Table> snap = context.getStore(NS).get("snap", List.class);
      if (snap == null) return;
      try (Connection c = SharedRowsGuard.connect()) {
        for (Table before : snap) restore(c, before, read(c, before.name()));
      }
    }

    static Table read(Connection c, String table) throws SQLException {
      List<String> pk = SharedRowsGuard.primaryKey(c, table);
      List<String> cols = new ArrayList<>();
      Map<List<String>, List<String>> rows = new LinkedHashMap<>();
      try (var st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
        int n = rs.getMetaData().getColumnCount();
        for (int i = 1; i <= n; i++) cols.add(rs.getMetaData().getColumnName(i));
        while (rs.next()) {
          List<String> key = new ArrayList<>();
          for (String k : pk) key.add(rs.getString(k));
          List<String> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) row.add(rs.getString(i));
          rows.put(key, row);
        }
      }
      return new Table(table, pk, cols, rows);
    }

    static void restore(Connection c, Table before, Table now) throws SQLException {
      String where = String.join(" AND ", before.pk().stream().map(k -> k + " = ?").toList());
      for (var e : now.rows().entrySet()) {
        List<String> old = before.rows().get(e.getKey());
        if (old == null) {
          try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + before.name() + " WHERE " + where)) {
            bind(ps, e.getKey(), 1);
            ps.executeUpdate();
          }
        } else if (!Objects.equals(old, e.getValue())) {
          String set = String.join(", ", before.cols().stream().map(col -> col + " = ?").toList());
          try (PreparedStatement ps = c.prepareStatement("UPDATE " + before.name() + " SET " + set + " WHERE " + where)) {
            bind(ps, old, 1);
            bind(ps, e.getKey(), old.size() + 1);
            ps.executeUpdate();
          }
        }
      }
      for (var e : before.rows().entrySet()) {
        if (now.rows().containsKey(e.getKey())) continue;
        String marks = String.join(", ", before.cols().stream().map(col -> "?").toList());
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO " + before.name() + " (" + String.join(", ", before.cols()) + ") VALUES (" + marks + ")")) {
          bind(ps, e.getValue(), 1);
          ps.executeUpdate();
        }
      }
    }

    private static void bind(PreparedStatement ps, List<String> values, int from) throws SQLException {
      for (int i = 0; i < values.size(); i++) ps.setString(from + i, values.get(i));
    }
  }
}
