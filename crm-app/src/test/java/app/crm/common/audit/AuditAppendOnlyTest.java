package app.crm.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.db.RuntimeGrants;
import app.crm.common.db.RuntimePrivilegeCheck;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 审计只增（技术方案 8.6；说明书 33 的 SJ-6）：没有改删入口；运行账号没有改、删、清空、改表、删触发器的权限，触发器是第二道；敏感字段只写"已改"。 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-audit-append-only")
@ActiveProfiles("test")
class AuditAppendOnlyTest {
  @Autowired
  Audit audit;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
  RequestMappingHandlerMapping mappings;

  @Value("${spring.datasource.url}")
  String url;
  @Value("${spring.flyway.user}")
  String migrateUser;
  @Value("${spring.flyway.password:}")
  String migratePassword;

  @Test
  @DisplayName("AC-33-02 审计没有修改、删除入口；用运行账号（crm-app 连库的账号）直接 UPDATE、DELETE、TRUNCATE、DROP TRIGGER、DROP / ALTER / RENAME TABLE 都失败；迁移账号改删也被触发器拦")
  void AC_33_02_只增不改不删() throws Exception {
    audit.write(new Entry(Actor.system(), "系统", "x", "1", "测试", null, Map.of("a", 1), null, null, null, false));
    long id = jdbc.queryForObject("SELECT MAX(id) FROM audit_log", Long.class);
    // 第一道：运行账号没有这些权限（PR #8 测试审查 🔴1：触发器挡不住 TRUNCATE、DROP TRIGGER）
    for (String sql : List.of("UPDATE audit_log SET action = 'changed' WHERE id = " + id, "DELETE FROM audit_log WHERE id = " + id, "TRUNCATE TABLE audit_log",
        "DROP TRIGGER audit_log_no_delete", "DROP TRIGGER audit_log_no_update", "DROP TABLE audit_log", "ALTER TABLE audit_log ADD COLUMN x INT",
        "ALTER TABLE audit_log DISABLE KEYS", "RENAME TABLE audit_log TO audit_log_old", "CREATE TABLE audit_log_copy LIKE audit_log",
        "CREATE TRIGGER t_x BEFORE INSERT ON audit_log FOR EACH ROW SET NEW.action = 'x'",
        "CREATE FUNCTION f_x() RETURNS INT DETERMINISTIC RETURN 1", "GRANT DELETE ON audit_log TO CURRENT_USER")) {
      assertThatThrownBy(() -> jdbc.execute(sql)).as(sql).hasStackTraceContaining("denied");
    }
    assertThat(jdbc.queryForObject("SELECT action FROM audit_log WHERE id = ?", String.class, id)).isEqualTo("测试");
    // 运行账号的权限正好是"按表授权、只增的表只有 SELECT、INSERT"
    assertThat(RuntimePrivilegeCheck.problems(jdbc.queryForList("SHOW GRANTS", String.class))).isEmpty();
    // 第二道：有权限的迁移账号逐行改、删也被触发器拦
    try (Connection c = DriverManager.getConnection(url, migrateUser, migratePassword); Statement st = c.createStatement()) {
      // 两个触发器都还在（运行账号没有 TRIGGER 权限，连看都看不到，所以用迁移账号查）
      try (var rs = st.executeQuery("SELECT COUNT(*) FROM information_schema.triggers WHERE event_object_table = 'audit_log' AND trigger_schema = DATABASE()")) {
        rs.next();
        assertThat(rs.getInt(1)).isEqualTo(2);
      }
      assertThatThrownBy(() -> st.executeUpdate("UPDATE audit_log SET action = 'changed' WHERE id = " + id)).hasMessageContaining("append-only");
      assertThatThrownBy(() -> st.executeUpdate("DELETE FROM audit_log WHERE id = " + id)).hasMessageContaining("append-only");
    }
    assertThat(jdbc.queryForObject("SELECT action FROM audit_log WHERE id = ?", String.class, id)).isEqualTo("测试");
    // 没有任何改、删审计的接口（列表 L12 在第 1 批 C 做，只有查询）
    mappings.getHandlerMethods().forEach((info, hm) -> {
      boolean auditPath = info.getPatternValues().stream().anyMatch(p -> p.toLowerCase().contains("audit"));
      if (auditPath) assertThat(info.getMethodsCondition().getMethods()).doesNotContain(RequestMethod.PUT, RequestMethod.DELETE, RequestMethod.PATCH);
    });
  }

  @Test
  @DisplayName("运行账号权限太大就拒绝启动：全局权限、库级权限（镜像建的整库账号）、只增的表多了 UPDATE / DELETE / DROP、能再授权、角色")
  void 运行账号权限检查() {
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT USAGE ON *.* TO `crm`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `crm`.`staff` TO `crm`@`%`",
        "GRANT SELECT, INSERT ON `crm`.`audit_log` TO `crm`@`%`"))).isEmpty();
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT ALL PRIVILEGES ON `crm`.* TO `crm`@`%`"))).singleElement().asString().contains("库级权限");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SUPER ON *.* TO `crm`@`%`"))).singleElement().asString().contains("全局权限");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SELECT, INSERT, DELETE ON `crm`.`audit_log` TO `crm`@`%`"))).singleElement().asString()
        .contains("audit_log").contains("DELETE");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SELECT, DROP ON `crm`.`staff` TO `crm`@`%`"))).singleElement().asString().contains("DROP");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SELECT, DELETE ON `crm`.`flyway_schema_history` TO `crm`@`%`"))).singleElement().asString()
        .contains("flyway_schema_history").contains("DELETE");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SELECT ON `crm`.`staff` TO `crm`@`%` WITH GRANT OPTION"))).singleElement().asString()
        .contains("GRANT OPTION");
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT `admin`@`%` TO `crm`@`%`"))).singleElement().asString().contains("不认识");
    // 回滚到 D2 之前的镜像再升回来：旧镜像的 RuntimeGrants 不认 approval_step 是只增表，会补上 UPDATE、DELETE；GRANT 只加不减，
    // 升回来时启动检查拒绝启动（要先 REVOKE，项目地图"环境和分支"的回滚步骤，PR #17 运维安全审查 🟡5）
    assertThat(RuntimePrivilegeCheck.problems(List.of("GRANT SELECT, INSERT, UPDATE, DELETE ON `crm`.`approval_step` TO `crm`@`%`"))).hasSize(2)
        .allSatisfy(p -> assertThat(p).contains("只增的表 approval_step"));
  }

  @Test
  @DisplayName("迁移跑完给运行账号按表授权：普通表四种、只增的表只有 SELECT、INSERT，Flyway 自己的记录表只能看")
  void 按表授权() {
    assertThat(RuntimeGrants.statements("crm", List.of("audit_log", "flyway_schema_history", "staff"), "crm", "%")).containsExactly(
        "REVOKE IF EXISTS UPDATE, DELETE ON `crm`.`audit_log` FROM 'crm'@'%'", "GRANT SELECT, INSERT ON `crm`.`audit_log` TO 'crm'@'%'",
        "GRANT SELECT ON `crm`.`flyway_schema_history` TO 'crm'@'%'", "GRANT SELECT, INSERT, UPDATE, DELETE ON `crm`.`staff` TO 'crm'@'%'");
  }

  @Test
  @DisplayName("只对只增的表收回改删（D3a 超出要求第 4 条）：REVOKE 只出现在 APPEND_ONLY 的表上、每张一条、排在它的 GRANT 前面；普通表、只读表一条 REVOKE 都没有")
  void 只收回只增表的改删() {
    List<String> tables = List.of("approval", "approval_step", "audit_log", "flyway_schema_history", "notice_read", "notify_template", "perf_event", "permission", "plan_rule", "chain_quota_member", "chain_quota", "staff", "staff_notice", "wallet_ledger");
    List<String> st = RuntimeGrants.statements("crm", tables, "crm", "%");
    List<String> revokes = st.stream().filter(x -> x.startsWith("REVOKE")).toList();
    assertThat(revokes).hasSize(RuntimeGrants.APPEND_ONLY.size());
    for (String t : tables) {
      String revoke = "REVOKE IF EXISTS UPDATE, DELETE ON `crm`.`" + t + "` FROM 'crm'@'%'";
      if (RuntimeGrants.APPEND_ONLY.contains(t)) {
        assertThat(st.indexOf(revoke)).as(t).isGreaterThanOrEqualTo(0).isLessThan(st.indexOf("GRANT SELECT, INSERT ON `crm`.`" + t + "` TO 'crm'@'%'"));
      } else {
        assertThat(st).as(t + " 不在只增名单里，不许 REVOKE").noneMatch(x -> x.startsWith("REVOKE") && x.contains("`" + t + "`"));
      }
    }
    assertThat(revokes).as("REVOKE 只收 UPDATE、DELETE，不碰 SELECT、INSERT").allMatch(x -> x.startsWith("REVOKE IF EXISTS UPDATE, DELETE ON "));
  }

  @Test
  @DisplayName("只增表名单和库里的触发器一一对应（PR #18 运维安全审查 🟢1）：名单里每张表都有 BEFORE UPDATE、BEFORE DELETE 两个触发器；反过来，有这两种触发器的表都在名单里")
  void 只增表都有拦改删触发器() throws Exception {
    // 用迁移账号看（information_schema.triggers 只列有 TRIGGER 权限的表，运行账号看不全）
    Map<String, java.util.Set<String>> byTable = new java.util.TreeMap<>();
    try (Connection c = DriverManager.getConnection(url, migrateUser, migratePassword); Statement st = c.createStatement();
        var rs = st.executeQuery("SELECT event_object_table, event_manipulation FROM information_schema.triggers WHERE trigger_schema = DATABASE()"
            + " AND action_timing = 'BEFORE' AND event_manipulation IN ('UPDATE', 'DELETE')")) {
      while (rs.next()) byTable.computeIfAbsent(rs.getString(1), k -> new java.util.TreeSet<>()).add(rs.getString(2));
    }
    assertThat(byTable).as("看到了触发器（账号没看错）").isNotEmpty();
    assertThat(triggerProblems(byTable, RuntimeGrants.APPEND_ONLY)).isEmpty();
    for (String t : TRIGGER_EXCEPTIONS) assertThat(byTable.get(t)).as(t + "（窄口子）两个触发器都要有").containsExactlyInAnyOrder("UPDATE", "DELETE");
  }

  /**
   * 不在只增名单、但有拦改删触发器的表（迁移检查窄口子，和 scripts/check-migrations.mjs 的 DEAL_COPY_TRIGGERS 一致）：
   * deal_copy 只追加（Amos 2026-12-21 同意，只限这张表，PR #94）。名单外只认这一张，而且两个触发器都要有。
   */
  static final java.util.Set<String> TRIGGER_EXCEPTIONS = java.util.Set.of("deal_copy");

  /** 名单和触发器对账：名单里的表缺拦改或拦删、有拦改删触发器的表不在名单里（窄口子 {@link #TRIGGER_EXCEPTIONS} 除外），都报 */
  static java.util.List<String> triggerProblems(Map<String, java.util.Set<String>> byTable, java.util.Collection<String> appendOnly) {
    Map<String, java.util.Set<String>> rest = new java.util.TreeMap<>(byTable);
    rest.keySet().removeAll(TRIGGER_EXCEPTIONS);
    return listProblems(rest, appendOnly);
  }

  static java.util.List<String> listProblems(Map<String, java.util.Set<String>> byTable, java.util.Collection<String> appendOnly) {
    java.util.List<String> bad = new java.util.ArrayList<>();
    for (String t : appendOnly) {
      java.util.Set<String> has = byTable.getOrDefault(t, java.util.Set.of());
      for (String op : java.util.List.of("UPDATE", "DELETE")) if (!has.contains(op)) bad.add(t + " 在只增名单里，但没有拦 " + op + " 的触发器");
    }
    for (String t : byTable.keySet()) if (!appendOnly.contains(t)) bad.add(t + " 有拦改删触发器，但不在只增名单（db/append-only.json）里");
    return bad;
  }

  @Test
  @DisplayName("对账的反例（变异确认）：名单里的表少了拦删、有触发器的表不在名单里，各报一条；对得上的不报")
  void 触发器对账反例() {
    Map<String, java.util.Set<String>> db = Map.of("a", java.util.Set.of("UPDATE", "DELETE"), "b", java.util.Set.of("UPDATE"), "c", java.util.Set.of("UPDATE", "DELETE"));
    assertThat(triggerProblems(db, java.util.List.of("a", "b"))).containsExactlyInAnyOrder("b 在只增名单里，但没有拦 DELETE 的触发器",
        "c 有拦改删触发器，但不在只增名单（db/append-only.json）里");
    assertThat(triggerProblems(Map.of("a", java.util.Set.of("UPDATE", "DELETE")), java.util.List.of("a"))).isEmpty();
    // 窄口子只放过 deal_copy 一张；别的名单外的表（例如 ib_account_owner）照报
    assertThat(triggerProblems(Map.of("deal_copy", java.util.Set.of("UPDATE", "DELETE"), "ib_account_owner", java.util.Set.of("UPDATE", "DELETE")), java.util.List.of()))
        .containsExactly("ib_account_owner 有拦改删触发器，但不在只增名单（db/append-only.json）里");
  }

  @Test
  @DisplayName("附带信息 extra 也打码（PR #18 运维安全审查 🟢4）：extra、改前改后里嵌套的对象和列表里的敏感字段都只写\"已改\"")
  void 附带信息也打码() {
    audit.write(new Entry(Actor.system(), "系统", "x", "mask", "打码测试", Map.of("inner", Map.of("password", "p1")), null,
        Map.of("token", "t1", "nested", Map.of("totpSecret", "s1", "list", List.of(Map.of("code", "c1"), "keep")), "api", "POST /x"), null, null, false));
    Map<String, Object> r = jdbc.queryForMap("SELECT before_json, extra_json FROM audit_log WHERE object_type = 'x' AND object_id = 'mask' ORDER BY id DESC LIMIT 1");
    String all = r.get("before_json") + " " + r.get("extra_json");
    for (String secret : List.of("p1", "t1", "s1", "c1")) assertThat(all).as(all).doesNotContain("\"" + secret + "\"");
    assertThat(String.valueOf(r.get("extra_json"))).contains("已改").contains("keep").contains("POST /x");
    assertThat(String.valueOf(r.get("before_json"))).contains("已改");
  }

  @Autowired
  RuntimeGrants grants;

  @Test
  @DisplayName("回滚到旧镜像再升回（D3a）：旧镜像给只增表补上的 UPDATE、DELETE 在新版迁移跑完后自动收回，启动检查不再拒绝；普通表的改删照旧")
  void 升回新版自动收回只增表的改删() throws Exception {
    String app = jdbc.queryForObject("SELECT SUBSTRING_INDEX(CURRENT_USER(), '@', 1)", String.class);
    try (Connection c = DriverManager.getConnection(url, migrateUser, migratePassword); Statement st = c.createStatement()) {
      try {
        // 模拟旧镜像的 RuntimeGrants：不认识新只增表，按普通表给了整套
        for (String t : List.of("staff_notice", "notice_read", "audit_log", "approval_step")) {
          st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON `" + c.getCatalog() + "`.`" + t + "` TO '" + app + "'@'%'");
        }
        assertThat(RuntimePrivilegeCheck.problems(jdbc.queryForList("SHOW GRANTS", String.class))).as("旧镜像留下的权限，启动检查会拒绝")
            .anyMatch(p -> p.contains("staff_notice")).anyMatch(p -> p.contains("notice_read"));
        grants.apply(c);
        List<String> after = jdbc.queryForList("SHOW GRANTS", String.class);
        assertThat(RuntimePrivilegeCheck.problems(after)).isEmpty();
        assertThat(after).anyMatch(g -> g.contains("`staff_notice`") && g.startsWith("GRANT SELECT, INSERT ON"));
        assertThat(after).as("普通表的改删没被收回").anyMatch(g -> g.contains("`staff`") && g.contains("UPDATE") && g.contains("DELETE"));
        assertThatThrownBy(() -> jdbc.execute("DELETE FROM notice_read WHERE staff_id = 0")).hasStackTraceContaining("denied");
      } finally {
        grants.apply(c);
      }
    }
  }

  @Test
  @DisplayName("敏感字段（密码、2FA、令牌、验证码、证件号）的改前改后只写\"已改\"（SJ-3）")
  void 敏感字段只写已改() {
    audit.write(new Entry(Actor.system(), "账号与权限", "staff", "s-mask", "测试脱敏", Map.of("password", "old-secret", "name", "甲"),
        Map.of("totp", "JBSWY3DPEHPK3PXP", "code", "123456", "name", "乙"), null, null, null, false));
    var row = jdbc.queryForMap("SELECT before_json, after_json FROM audit_log WHERE object_id = 's-mask' ORDER BY id DESC LIMIT 1");
    String all = row.values().toString();
    assertThat(all).doesNotContain("old-secret").doesNotContain("JBSWY3DPEHPK3PXP").doesNotContain("123456").contains("已改").contains("乙");
  }
}
