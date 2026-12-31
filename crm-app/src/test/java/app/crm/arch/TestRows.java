package app.crm.arch;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 用例自己清理业务表（{@link LeftoverRowsGuard}）：类开始前 {@link #mark()}，类结束 {@link #deleteSince} 删掉 LeftoverRowsGuard.TABLES 里 id 更大的行，
 * 连同外键指向它们的子表行（按 information_schema 里的外键一层层往下找，先删子表；自己指向自己的外键先置空）。
 *
 * <p>用迁移账号连库（同 {@code application-test.yml} 的 flyway 账号）：运行账号对部分表没有 DELETE。
 * 只删 id 大于开始值的行和它们的子行；不碰别的类留下的行。子表里有不许删的（审计、业绩事件这类带"禁止删除"触发器的）会抛错——
 * 这样的类不能用它清理，要么不造这类子行，要么进存量名单。
 *
 * <p>用法：
 * <pre>{@code
 * static LeftoverRowsGuard.Marks marks;
 * @BeforeAll static void markRows() { marks = TestRows.mark(); }
 * @AfterAll static void deleteRows() { TestRows.deleteSince(marks); }
 * }</pre>
 * 表还没建（全新库，第一个起上下文的类）时 {@link #mark()} 按全 0 记，类结束照样删掉本类造的行，和守卫的口径一致（{@link LeftoverRowsGuard#beforeMigration}）；
 * 这 4 张表迁移不插行（{@code LeftoverRowsGuardTest} 核对），按 0 删不会删到迁移自带的行。
 */
public final class TestRows {
  private TestRows() {}

  /** 记下每张表现在的 MAX(id)；表还没建（库还没迁移）按全 0 记（{@link #beforeMigration}）；别的连不上库的情况返回 null */
  public static LeftoverRowsGuard.Marks mark() {
    try (Connection c = connectMigrate()) {
      return LeftoverRowsGuard.marks(c);
    } catch (SQLException e) {
      return beforeMigration(e);
    }
  }

  /** MySQL：表不存在 */
  static final int NO_SUCH_TABLE = 1146;

  /**
   * 迁移账号连得上、但表还没建（全新库，第一个起上下文的类开始时还没跑迁移）：开始值按全 0 记，和 {@link LeftoverRowsGuard#beforeMigration} 口径一致——
   * 以前返回 null，类结束时 {@link #deleteSince} 什么都不删，守卫却按 0 记，排第一的类造的行就被判"留下了"（#145"排第一的类量成 0"第 2 次，#256 审查 🟡5）。
   * 这 4 张表迁移不插行，按 0 删不会删到迁移自带的行。别的错（连不上库、没权限）返回 null，什么都不删。
   */
  static LeftoverRowsGuard.Marks beforeMigration(SQLException e) {
    if (e.getErrorCode() != NO_SUCH_TABLE) return null;
    java.util.Map<String, Long> m = new java.util.LinkedHashMap<>();
    for (String t : LeftoverRowsGuard.TABLES) m.put(t, 0L);
    return new LeftoverRowsGuard.Marks(m);
  }

  /**
   * 删掉 {@code marks} 之后每张表新增的行和它们的子行（一个事务），删完核对每张表都不再有 id 更大的行；返回删完后的留行（应该全是 0）。
   * {@code marks} 为 null 时什么都不做、返回 null。
   */
  public static LeftoverRowsGuard.Leftover deleteSince(LeftoverRowsGuard.Marks marks) {
    if (marks == null) return null;
    try (Connection c = connectMigrate()) {
      c.setAutoCommit(false);
      try {
        // 在审登记（没有外键）、资金单先删（它的子表：挂起原因、对账差异、回调），再删客户（客户的资金单此时已删），最后删员工（客户的销售指向员工）
        for (String t : List.of("review_scope", "fund_tx", "customer", "staff")) {
          deleteWhere(c, t, "id > ?", List.of(marks.maxIds().get(t)), 0);
        }
        LeftoverRowsGuard.Leftover after = LeftoverRowsGuard.leftover(c, marks);
        c.commit();
        return after;
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    } catch (SQLException e) {
      throw new IllegalStateException("清理本类造的业务表行失败：" + e.getMessage(), e);
    }
  }

  /**
   * 能删的都删（#145 收尾，主会话 12-24 授权改 7 个别人的类）：{@code marks} 之后新增的行逐行删（连同子表行），每行一个保存点；
   * 子表里有只增表（触发器禁止删除，如 wallet_ledger、audit_log、perf_event、approval_step）或外键挡住的那行回滚、留下，别的照删；
   * 其他错误照常抛（{@link #keptOnPurpose}）。
   * 留下的行照样由 {@link LeftoverRowsGuard} 按存量名单核，不会被藏起来。返回删完后的留行；{@code marks} 为 null 时什么都不做、返回 null。
   */
  public static LeftoverRowsGuard.Leftover deleteDeletableSince(LeftoverRowsGuard.Marks marks) {
    if (marks == null) return null;
    try (Connection c = connectMigrate()) {
      c.setAutoCommit(false);
      try {
        for (String t : List.of("review_scope", "fund_tx", "customer", "staff")) {
          List<Long> ids = new ArrayList<>();
          try (PreparedStatement ps = c.prepareStatement("SELECT id FROM " + t + " WHERE id > ? ORDER BY id DESC")) {
            ps.setObject(1, marks.maxIds().get(t));
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) ids.add(rs.getLong(1));
            }
          }
          for (long id : ids) {
            java.sql.Savepoint sp = c.setSavepoint();
            try {
              deleteWhere(c, t, "id = ?", List.of(id), 0);
              c.releaseSavepoint(sp);
            } catch (SQLException blocked) {
              if (!keptOnPurpose(blocked)) throw blocked; // 别的错（锁等待超时、死锁、连接断了……）照常抛，不当成"删不掉"
              c.rollback(sp); // 只增表触发器或外键挡住：这行留下
              System.err.println("[TestRows] 留下 " + t + " id=" + id + "：" + blocked.getMessage()); // CI 日志里查每行为什么删不掉
            }
          }
        }
        LeftoverRowsGuard.Leftover after = LeftoverRowsGuard.leftover(c, marks);
        c.commit();
        return after;
      } catch (SQLException | RuntimeException e) {
        c.rollback();
        throw e;
      }
    } catch (SQLException e) {
      throw new IllegalStateException("清理本类造的业务表行失败：" + e.getMessage(), e);
    }
  }

  /**
   * 哪些删除失败算"这行就该留下"（#145 复审 🟡B）：只增表的禁止删除触发器（SIGNAL SQLSTATE '45000'，MySQL 错误号 1644）、
   * 外键挡住（1451：还有别的行指着它，且那张子表不在本工具按外键往下删的范围里）。其余一律不算，照常抛。
   */
  static boolean keptOnPurpose(SQLException e) {
    return e.getErrorCode() == 1451 || (e.getErrorCode() == 1644 && "45000".equals(e.getSQLState()));
  }

  /**
   * 类级收尾扩展：类开始前（在类自己的 @BeforeAll 之前）记 {@link #mark()}，类结束（在类自己的 @AfterAll 之后、残留检查之前）调
   * {@link #deleteDeletableSince}。用法：测试类上加 {@code @ExtendWith(TestRows.CleanupAfterClass.class)}。
   */
  public static final class CleanupAfterClass implements org.junit.jupiter.api.extension.BeforeAllCallback, org.junit.jupiter.api.extension.AfterAllCallback {
    private static final org.junit.jupiter.api.extension.ExtensionContext.Namespace NS =
        org.junit.jupiter.api.extension.ExtensionContext.Namespace.create(CleanupAfterClass.class);

    @Override
    public void beforeAll(org.junit.jupiter.api.extension.ExtensionContext ctx) {
      LeftoverRowsGuard.Marks m = mark();
      if (m != null) ctx.getStore(NS).put("marks", m);
    }

    @Override
    public void afterAll(org.junit.jupiter.api.extension.ExtensionContext ctx) {
      deleteDeletableSince(ctx.getStore(NS).get("marks", LeftoverRowsGuard.Marks.class));
    }
  }

  /** 外键：子表、子表列、父表被指向的列 */
  record Fk(String childTable, String childColumn, String parentColumn) {}

  static List<Fk> children(Connection c, String table) throws SQLException {
    List<Fk> out = new ArrayList<>();
    try (PreparedStatement ps = c.prepareStatement("SELECT table_name, column_name, referenced_column_name FROM information_schema.key_column_usage"
        + " WHERE table_schema = DATABASE() AND referenced_table_schema = DATABASE() AND referenced_table_name = ? ORDER BY table_name, column_name")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.add(new Fk(rs.getString(1), rs.getString(2), rs.getString(3)));
      }
    }
    return out;
  }

  private static void deleteWhere(Connection c, String table, String cond, List<Object> args, int depth) throws SQLException {
    if (depth > 8) throw new SQLException("外键链太深（> 8 层）：" + table);
    for (Fk fk : children(c, table)) {
      // 父行集合包一层派生表：MySQL 不许在改 / 删一张表时子查询直接读同一张表
      String parents = "SELECT x." + fk.parentColumn() + " FROM (SELECT " + fk.parentColumn() + " FROM " + table + " WHERE " + cond + ") x";
      if (fk.childTable().equals(table)) {
        // 自己指向自己（如上级 IB）：先把指向要删的行的引用置空
        exec(c, "UPDATE " + table + " SET " + fk.childColumn() + " = NULL WHERE " + fk.childColumn() + " IN (" + parents + ")", args);
      } else {
        deleteWhere(c, fk.childTable(), fk.childColumn() + " IN (" + parents + ")", args, depth + 1);
      }
    }
    exec(c, "DELETE FROM " + table + " WHERE " + cond, args);
  }

  private static void exec(Connection c, String sql, List<Object> args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
      ps.executeUpdate();
    }
  }

  /** 迁移账号连测试库（地址同 {@link SharedRowsGuard#connect}，账号、密码和 application-test.yml 的 flyway 同一组环境变量） */
  /**
   * 只删 {@code review_scope} 里 {@code marks} 之后新增的行（返佣在审登记，没有外键、不连钱包流水：客户删不掉的类也能删它；#130 ②，
   * crm-leftover-rows#2——并发用例每次留的行数不一样，留着名单对不上）。返回删完还剩几行（应为 0）；{@code marks} 为 null 时什么都不做、返回 0。
   */
  public static int deleteReviewScopeSince(LeftoverRowsGuard.Marks marks) {
    if (marks == null) return 0;
    long from = marks.maxIds().get("review_scope");
    try (Connection c = connectMigrate()) {
      exec(c, "DELETE FROM review_scope WHERE id > ?", List.of(from));
      try (var ps = c.prepareStatement("SELECT COUNT(*) FROM review_scope WHERE id > ?")) {
        ps.setLong(1, from);
        try (var rs = ps.executeQuery()) {
          rs.next();
          return rs.getInt(1);
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException("清理本类写的 review_scope 失败：" + e.getMessage(), e);
    }
  }

  /**
   * 不起 Spring 上下文的连库用例（LeftoverRowsGuardTest）先跑一次迁移，和 crm-app 启动时一样：迁移账号跑 Flyway，跑完 RuntimeGrants 给运行账号按表授权。
   * 库已是最新时什么都不迁、只重新授权一遍。#145 复审 🟡2：按名字字母序它排在最前面时，库还没迁移，运行账号连库报 1044。
   */
  public static void migrate() {
    String url = env("CRM_DB_URL", "jdbc:mysql://127.0.0.1:3306/crm_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&connectionTimeZone=UTC");
    org.flywaydb.core.Flyway.configure()
        .dataSource(url, env("CRM_DB_MIGRATE_USER", "crm_migrate"), env("CRM_DB_MIGRATE_PASSWORD", ""))
        .locations("classpath:db/migration")
        .callbacks(new app.crm.common.db.RuntimeGrants(env("CRM_DB_USER", "crm_app"), "%"))
        .load()
        .migrate();
  }

  public static Connection connectMigrate() throws SQLException {
    String url = env("CRM_DB_URL", "jdbc:mysql://127.0.0.1:3306/crm_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC&connectionTimeZone=UTC");
    return DriverManager.getConnection(url, env("CRM_DB_MIGRATE_USER", "crm_migrate"), env("CRM_DB_MIGRATE_PASSWORD", ""));
  }

  private static String env(String name, String fallback) {
    String v = System.getenv(name);
    return v == null || v.isEmpty() ? fallback : v;
  }
}
