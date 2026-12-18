package app.crm.common.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 数据库两个账号（PR #8 测试审查 🔴1、运维安全 🟡2）：迁移账号（Flyway 用，有建表、建触发器的权限）和运行账号（crm-app 平时连库用）分开。
 * 每次迁移跑完，用迁移账号给运行账号按表授权：普通表 SELECT、INSERT、UPDATE、DELETE；只增的表（{@link #APPEND_ONLY}）只给 SELECT、INSERT；Flyway 的迁移记录只给 SELECT。
 * 运行账号没有库级、全局权限，所以 TRUNCATE、DROP、ALTER、RENAME、建删触发器、建存储函数都做不了；触发器还在，是第二道防线。
 * 新加的表下一次迁移跑完自动授权，不用在迁移脚本里写 GRANT。运行账号的权限对不对，启动时由 {@link RuntimePrivilegeCheck} 再查一遍。
 *
 * <p>只增的表先收回 UPDATE、DELETE 再授权（第 1 批 D3a，D3 方案"超出要求"第 4 条）：回滚到旧镜像时，旧镜像不认识新的只增表，会给它补上整套改删权限；
 * GRANT 只加不减，以前升回新版前要手动 REVOKE，不然 {@link RuntimePrivilegeCheck} 拒绝启动。现在每次迁移跑完自动收回（{@code REVOKE IF EXISTS}，
 * 没有这项权限也不报错）。只对 {@link #APPEND_ONLY} 里的表收回，别的表一概不 REVOKE。
 */
@Component
public class RuntimeGrants implements Callback {
  private static final Logger log = LoggerFactory.getLogger(RuntimeGrants.class);
  /**
   * 只增不改不删的表（approval_step：审批步骤只在通过 / 驳回时写一条，第 1 批 D2；staff_notice、notice_read：站内信和已读记录，第 1 批 D3a）。
   * 名单只有一份：{@code db/append-only.json}，scripts/check-migrations.mjs 读同一个文件（PR #18 运维安全审查 🟢1：原来两边各写一份、测试用正则读 Java 核对）。
   */
  static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,32}");
  public static final Set<String> APPEND_ONLY = loadAppendOnly();
  /** 运行账号只能看的表：Flyway 自己的迁移记录 */
  public static final Set<String> READ_ONLY = Set.of("flyway_schema_history", "permission");

  private final String appUser;
  private final String appHost;

  public RuntimeGrants(@Value("${crm.db.app-user:}") String appUser, @Value("${crm.db.app-host:%}") String appHost) {
    this.appUser = appUser.strip();
    this.appHost = appHost.strip();
  }

  static Set<String> loadAppendOnly() {
    try (var in = RuntimeGrants.class.getResourceAsStream("/db/append-only.json")) {
      if (in == null) throw new IllegalStateException("缺少 db/append-only.json");
      var tables = tools.jackson.databind.json.JsonMapper.builder().build().readTree(in).get("tables");
      java.util.Set<String> out = new java.util.LinkedHashSet<>();
      for (var t : tables) {
        String n = t.asString();
        if (!NAME.matcher(n).matches()) throw new IllegalStateException("db/append-only.json 里的表名不合法：" + n);
        out.add(n);
      }
      if (out.isEmpty()) throw new IllegalStateException("db/append-only.json 的 tables 是空的");
      return Set.copyOf(out);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("读不了 db/append-only.json", e);
    }
  }

  @Override
  public boolean supports(Event event, Context context) {
    return event == Event.AFTER_MIGRATE;
  }

  @Override
  public boolean canHandleInTransaction(Event event, Context context) {
    return true;
  }

  @Override
  public void handle(Event event, Context context) {
    apply(context.getConnection());
  }

  /** 用迁移账号的连接执行 {@link #statements}（测试里直接调，验证回滚再升回时多出来的改删被收回） */
  public void apply(Connection c) {
    if (!NAME.matcher(appUser).matches()) throw new IllegalStateException("运行账号名（crm.db.app-user / CRM_DB_USER）只能是字母、数字、下划线");
    if (!appHost.matches("[A-Za-z0-9_.%:-]{1,64}")) throw new IllegalStateException("运行账号的主机（crm.db.app-host）不合法");
    try {
      String schema = c.getCatalog();
      for (String sql : statements(schema, tables(c, schema), appUser, appHost)) {
        try (Statement st = c.createStatement()) {
          st.execute(sql);
        }
      }
      log.info("已给运行账号 {} 按表授权（{} 库；只增的表只给 SELECT、INSERT，多出来的改删已收回）", appUser, schema);
    } catch (SQLException e) {
      throw new IllegalStateException("给运行账号授权失败（迁移账号要有 crm 库的 GRANT OPTION）：" + e.getMessage(), e);
    }
  }

  private static List<String> tables(Connection c, String schema) throws SQLException {
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps = c.prepareStatement(
        "SELECT table_name FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY table_name")) {
      ps.setString(1, schema);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) out.add(rs.getString(1));
      }
    }
    return out;
  }

  /** 要执行的 REVOKE、GRANT（只增的表先收回改删；Flyway 自己的记录表只给 SELECT） */
  public static List<String> statements(String schema, List<String> tables, String user, String host) {
    List<String> out = new ArrayList<>();
    for (String t : tables) {
      if (!NAME.matcher(t).matches() || !NAME.matcher(schema).matches()) throw new IllegalStateException("表名或库名不合法：" + schema + "." + t);
      String privs = READ_ONLY.contains(t.toLowerCase()) ? "SELECT" : APPEND_ONLY.contains(t.toLowerCase()) ? "SELECT, INSERT" : "SELECT, INSERT, UPDATE, DELETE";
      if (APPEND_ONLY.contains(t.toLowerCase())) {
        out.add("REVOKE IF EXISTS UPDATE, DELETE ON `" + schema + "`.`" + t + "` FROM '" + user + "'@'" + host + "'");
      }
      out.add("GRANT " + privs + " ON `" + schema + "`.`" + t + "` TO '" + user + "'@'" + host + "'");
    }
    return out;
  }

  @Override
  public String getCallbackName() {
    return "crm-runtime-grants";
  }
}
