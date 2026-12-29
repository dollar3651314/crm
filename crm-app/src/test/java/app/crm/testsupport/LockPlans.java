package app.crm.testsupport;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 加锁读的执行计划用例共用（crm-lock-index-check#1）：语句里写了 FORCE INDEX (索引)，EXPLAIN 里锁的那张表也确实走这个索引。
 * 表上有两个以上能用的二级索引时，不钉死索引优化器会随统计信息换，两个并发事务走不同的索引、锁的顺序不同就死锁（#223 AlertRecipientRepo）。
 * 用例防的是：有人把 FORCE INDEX 删了、改了索引名、或者索引被迁移删掉 / 改了列（FORCE INDEX 指的索引用不上时 MySQL 退回全表扫，不报错）。
 * 哪些语句要钉死由 scripts/check-lock-index.mjs 在 CI basic 里查；这里只核对钉的那个在真库上生效。
 */
public final class LockPlans {
  private LockPlans() {}

  /** sql 里写了 FORCE INDEX (index)，EXPLAIN 里别名 alias 那一行的 key 是 index；args 是占位符的值（空表也行，FORCE INDEX 不看数据） */
  public static void assertUses(JdbcTemplate jdbc, String sql, String alias, String index, Object... args) {
    assertThat(sql).contains("FORCE INDEX (" + index + ")");
    List<Map<String, Object>> plan = jdbc.queryForList("EXPLAIN " + sql, args);
    Map<String, Object> row = plan.stream().filter(r -> alias.equals(r.get("table"))).findFirst().orElse(null);
    assertThat(row).as("EXPLAIN 里有别名 %s 那一行：%s", alias, plan).isNotNull();
    assertThat(row.get("key")).as("%s 走的索引（EXPLAIN：%s）", alias, plan).isEqualTo(index);
  }
}
