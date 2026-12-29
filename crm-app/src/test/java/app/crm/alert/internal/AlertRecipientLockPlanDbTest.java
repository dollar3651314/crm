package app.crm.alert.internal;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * crm-flaky-alert#1：AlertRecipientTest.AC_08_56 并发删除偶发 409 STATE_CHANGED（CI 第 0 轮，第 3 次以上）的根因是锁一类那一句的执行计划随统计信息变：
 * 一类只有两三行时走 uk_alert_recipient（覆盖索引 + filesort），一类行多时走 idx_alert_recipient_cat。统计信息在两个并发删除之间重算，
 * 两个事务各走一条索引，互相等对方锁着的记录 → 死锁。{@link AlertRecipientRepo#LOCK_CATEGORY_SQL} 用 FORCE INDEX 钉死；
 * 这里在"会让优化器选不同索引"的两种统计信息下都 EXPLAIN 一次，必须都走 idx_alert_recipient_cat。
 *
 * <p>alert_recipient 是共用表（arch/SharedRowsGuard）：只插、只删自己那一类 {@link #PROBE}（不是 6 类之一，页面和别的用例都不会碰到），
 * 别的行不动，结束时删干净；ANALYZE 只改统计信息。
 */
@SpringBootTest(properties = "crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-alert-lock-plan")
@ActiveProfiles("test")
class AlertRecipientLockPlanDbTest {
  @Autowired
  JdbcTemplate jdbc;

  static final String INDEX = "idx_alert_recipient_cat";
  /** 这条用例自己的"类别"：列是 varchar，不是 6 类之一 */
  static final String PROBE = "PLANPROBE";

  /** 自己这一类正好 n 行，重算统计信息 */
  void probeRows(int n) {
    jdbc.update("DELETE FROM alert_recipient WHERE category = ?", PROBE);
    for (int i = 0; i < n; i++) {
      jdbc.update("INSERT INTO alert_recipient (category, email, created_at) VALUES (?, ?, UTC_TIMESTAMP(3))", PROBE, "plan" + i + "@example.test");
    }
    jdbc.execute("ANALYZE TABLE alert_recipient");
  }

  String key(String sql) {
    List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql, PROBE);
    assertThat(plan).hasSize(1);
    return (String) plan.get(0).get("key");
  }

  @Test
  @DisplayName("锁一类的那一句钉死走 idx_alert_recipient_cat：一类 2 行、40 行两种统计信息下 EXPLAIN 都走它；不钉的同一句在这两种统计信息下走的索引不一样（死锁的前提）")
  void lockCategoryPlanDoesNotFollowStats() {
    assertThat(AlertRecipientRepo.LOCK_CATEGORY_SQL).contains("FORCE INDEX (" + INDEX + ")");
    String unpinned = AlertRecipientRepo.LOCK_CATEGORY_SQL.replace("FORCE INDEX (" + INDEX + ") ", "");
    assertThat(unpinned).doesNotContain("FORCE INDEX");
    try {
      probeRows(2);
      String fewRows = key(unpinned);
      assertThat(key(AlertRecipientRepo.LOCK_CATEGORY_SQL)).as("一类 2 行").isEqualTo(INDEX);
      probeRows(40);
      String manyRows = key(unpinned);
      assertThat(key(AlertRecipientRepo.LOCK_CATEGORY_SQL)).as("一类 40 行").isEqualTo(INDEX);
      // 前提核对（#223 审查 🟡1）：上面两条是产品断言；这一条只证明造的场景确实会让不钉索引的写法换索引，依赖优化器，MySQL 升级后可能变
      assertThat(fewRows).as("【前提核对，不是产品回归】不钉索引时计划应随统计信息变（实际 2 行走 %s、40 行走 %s）：优化器变了，要换一种造数让它换索引，"
          + "产品语句（钉了 FORCE INDEX）上面两条已经通过", fewRows, manyRows).isNotEqualTo(manyRows);
    } finally {
      jdbc.update("DELETE FROM alert_recipient WHERE category = ?", PROBE);
    }
  }
}
