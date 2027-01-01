package app.crm.arch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link SharedRowsGuard} 本身：三种情况都能报出来、没变时不报；全局注册真的打开了（不然检查悄悄不跑） */
class SharedRowsGuardTest {
  static SharedRowsGuard.Snapshot snap(Map<String, String> symbols) {
    Map<String, Map<String, String>> t = new LinkedHashMap<>();
    for (String name : SharedRowsGuard.TABLES) t.put(name, Map.of());
    t.put("mt_symbol", symbols);
    return new SharedRowsGuard.Snapshot(t);
  }

  @Test
  @DisplayName("多了的行、内容变了的行、少了的行都报，报出表名和主键；完全一样不报")
  void reportsAddedChangedRemoved() {
    var before = snap(Map.of("symbol=EURUSD", "path=Forex\u0001digits=5\u0001", "symbol=XAUUSD", "path=Metals\u0001"));
    assertThat(SharedRowsGuard.diff(before, before)).isEmpty();
    var after = snap(Map.of("symbol=EURUSD", "path=Forex\\Major\u0001digits=5\u0001", "symbol=ACATSYM", "path=Acat\u0001"));
    List<String> p = SharedRowsGuard.diff(before, after);
    assertThat(p).containsExactlyInAnyOrder("mt_symbol 多了一行（插了没删）：symbol=ACATSYM", "mt_symbol 这一行内容变了（改了没改回）：symbol=EURUSD（path：Forex → Forex\\Major）",
        "mt_symbol 少了一行（删了不是自己插的行）：symbol=XAUUSD");
  }

  @Test
  @DisplayName("全局注册打开了：junit-platform.properties 开了自动注册，META-INF/services 正好列了 SharedRowsGuard、LeftoverRowsGuard、AfterCommitTxGuard、DispatchIdleGuard 四个")
  void registered() throws IOException {
    assertThat(Files.readString(Path.of("src/test/resources/junit-platform.properties"))).contains("junit.jupiter.extensions.autodetection.enabled=true");
    assertThat(Files.readString(Path.of("src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension")).trim())
        .isEqualTo("app.crm.arch.SharedRowsGuard\napp.crm.arch.LeftoverRowsGuard\napp.crm.arch.AfterCommitTxGuard\napp.crm.arch.DispatchIdleGuard");
    // crm-regression-fix-a#2：AfterCommitTxGuard 还要给每个起 Spring 的测试套上事务管理器的那一层（自动配置登记）；
    // crm-flaky-audit#2：DispatchIdleGuard 要在每个容器里记下发送线程池（自动配置登记）
    assertThat(Files.readString(Path.of("src/test/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")).trim())
        .isEqualTo("app.crm.arch.AfterCommitTxGuard\napp.crm.arch.DispatchIdleGuard");
  }

  @Test
  @DisplayName("连得上测试库时快照里每张共用表都取到了（库在、表在时不会悄悄跳过）")
  void snapshotsWhenDbIsThere() {
    SharedRowsGuard.Snapshot s = SharedRowsGuard.take();
    // 设了库地址（CI 的 backend job、本机按 CI 跑）就一定要取得到：取不到等于整个检查悄悄不跑
    if (System.getenv("CRM_DB_URL") != null) assertThat(s).as("设了 CRM_DB_URL 却取不到共用表快照").isNotNull();
    if (s != null) assertThat(s.tables().keySet()).containsExactlyElementsOf(SharedRowsGuard.TABLES);
  }

  @Test
  @DisplayName("crm-sysparam-fix#1：sys_param 只有 version（写过几次的计数）变了不报；param_value 变了照样报（设了库地址时实际连库核）")
  void sysParamVersionOnly() throws Exception {
    if (System.getenv("CRM_DB_URL") == null) return; // 没起库只跑单元测试时不核；CI 的 backend job 有库
    try (var c = SharedRowsGuard.connect(); var st = c.createStatement()) {
      st.executeUpdate("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES ('srg.ver', 'a', '2026-12-01 00:00:00', 1)");
      try {
        SharedRowsGuard.Snapshot before = SharedRowsGuard.take();
        st.executeUpdate("UPDATE sys_param SET version = version + 2 WHERE param_key = 'srg.ver'");
        assertThat(SharedRowsGuard.diff(before, SharedRowsGuard.take())).noneMatch(x -> x.contains("srg.ver"));
        st.executeUpdate("UPDATE sys_param SET param_value = 'b', version = version + 1 WHERE param_key = 'srg.ver'");
        assertThat(SharedRowsGuard.diff(before, SharedRowsGuard.take())).anySatisfy(x -> assertThat(x).contains("srg.ver").contains("param_value"));
        // 别的共用表不按这一条放过 version 这类列：只对 sys_param
        assertThat(SharedRowsGuard.TABLE_META_COLUMNS).containsOnlyKeys("sys_param");
      } finally {
        st.executeUpdate("DELETE FROM sys_param WHERE param_key = 'srg.ver'");
      }
    }
  }

  @Test
  @DisplayName("@RestoresSharedRows 的改回：多出来的行删掉、改过的值改回去、删掉的行插回来（设了库地址时实际连库核）")
  void restoreUndoesAddChangeRemove() throws Exception {
    if (System.getenv("CRM_DB_URL") == null) return; // 没起库只跑单元测试时不核；CI 的 backend job 有库
    try (var c = SharedRowsGuard.connect(); var st = c.createStatement()) {
      st.executeUpdate("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES ('srg.keep', 'a', '2026-12-01 00:00:00', 1),"
          + " ('srg.gone', 'b', '2026-12-01 00:00:00', 1)");
      try {
        var before = RestoresSharedRows.Restore.read(c, "sys_param");
        st.executeUpdate("UPDATE sys_param SET param_value = 'changed', updated_at = '2026-12-02 00:00:00' WHERE param_key = 'srg.keep'");
        st.executeUpdate("DELETE FROM sys_param WHERE param_key = 'srg.gone'");
        st.executeUpdate("INSERT INTO sys_param (param_key, param_value, updated_at, updated_by) VALUES ('srg.new', 'c', '2026-12-02 00:00:00', 1)");
        RestoresSharedRows.Restore.restore(c, before, RestoresSharedRows.Restore.read(c, "sys_param"));
        assertThat(RestoresSharedRows.Restore.read(c, "sys_param").rows()).isEqualTo(before.rows());
      } finally {
        st.executeUpdate("DELETE FROM sys_param WHERE param_key IN ('srg.keep', 'srg.gone', 'srg.new')");
      }
    }
  }

  /** 标了 @RestoresSharedRows 的测试类（完整类名）。只许变短：能用 @AfterEach 删自己那几行的就别标（#130 审查 🟡1） */
  static final java.util.Set<String> RESTORES = java.util.Set.of(
      "app.crm.admin.auth.AlertMailFailsTest", "app.crm.admin.auth.HomeTodoTest", "app.crm.mtsync.MtSyncDbTest", "app.crm.mtsync.MtSyncPerfTest",
      "app.crm.rebate.contract.CommissionEdgesTest", "app.crm.rebate.RebateSymbolGoneDbTest");

  @Test
  @DisplayName("@RestoresSharedRows 登记名单：扫测试类，标了注解的正好是名单里这 6 个（多一个红、名单里的类不再标也红）")
  void restoresRegistered() {
    var found = new java.util.TreeSet<String>();
    for (var c : new com.tngtech.archunit.core.importer.ClassFileImporter().withImportOption(com.tngtech.archunit.core.importer.ImportOption.Predefined.ONLY_INCLUDE_TESTS)
        .importPackages("app.crm")) {
      if (c.isAnnotatedWith(RestoresSharedRows.class)) found.add(c.getName());
    }
    assertThat(found).as("标了 @RestoresSharedRows 的类要登记进 RESTORES，名单只许变短").isEqualTo(new java.util.TreeSet<>(RESTORES));
  }
}
