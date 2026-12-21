package app.crm.rebate.calc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B5-2：成交副本 deal_copy 只追加（技术方案 3.11；经 Amos 12-21 同意进只增名单 db/append-only.json）。
 * 第一道：运行账号（应用连库用的）对 deal_copy 只有 SELECT、INSERT，UPDATE / DELETE 因为没有权限被拒（RuntimeGrants 迁移后收回）；
 * 第二道：就算有权限的账号（这里用迁移账号）改删，V38 两个触发器也拒。处理状态在 deal_calc，照常能改。
 */
@SpringBootTest(properties = {"crm.ops.token-file=${java.io.tmpdir}/crm-ops-token-deal-copy"})
@ActiveProfiles("test")
class DealCopyAppendOnlyDbTest {
  static final AtomicLong SEQ = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L * 1000 + 900_000_000_000L);

  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  org.springframework.core.env.Environment env;

  @Test
  @DisplayName("B5-2 deal_copy 只追加：运行账号 UPDATE（任何列、含 ON DUPLICATE KEY UPDATE）和 DELETE 因没有权限被拒；迁移账号改删被触发器拒；行原样不动；deal_calc 的状态能改")
  void appendOnly() throws Exception {
    long deal = SEQ.incrementAndGet();
    LocalDateTime t = LocalDateTime.of(2027, 2, 1, 10, 0);
    jdbc.update("INSERT INTO deal_copy (deal, login, position_id, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset,"
        + " server_day, symbol_group, seen_after_mt5_utc, raw_json) VALUES (?, 7001, NULL, 'EURUSD', 1, 1, 10000, 10000, ?, ?, 2, ?, 'Forex', ?, JSON_OBJECT())",
        deal, t.plusHours(2), t, LocalDate.of(2027, 2, 1), t);
    jdbc.update("INSERT INTO deal_calc (deal, time_utc, calc_status) VALUES (?, ?, 'PENDING')", deal, t);

    // 第一道：权限（MySQL 1142 "UPDATE / DELETE command denied to user"）
    assertThatThrownBy(() -> jdbc.update("UPDATE deal_copy SET volume_raw = 1 WHERE deal = ?", deal)).isInstanceOf(DataAccessException.class)
        .rootCause().hasMessageContaining("UPDATE command denied");
    assertThatThrownBy(() -> jdbc.update("INSERT INTO deal_copy (deal, login, symbol, action, entry, volume_raw, volume_closed_raw, time_server, time_utc, server_offset,"
        + " server_day, seen_after_mt5_utc, raw_json) VALUES (?, 7001, 'X', 1, 1, 1, 1, ?, ?, 2, ?, ?, JSON_OBJECT()) ON DUPLICATE KEY UPDATE deal = deal",
        deal, t, t, LocalDate.of(2027, 2, 1), t)).rootCause().hasMessageContaining("UPDATE command denied");
    assertThatThrownBy(() -> jdbc.update("DELETE FROM deal_copy WHERE deal = ?", deal)).isInstanceOf(DataAccessException.class)
        .rootCause().hasMessageContaining("DELETE command denied");

    // 第二道：触发器（迁移账号有全部权限）
    try (java.sql.Connection c = java.sql.DriverManager.getConnection(env.getRequiredProperty("spring.datasource.url"), env.getRequiredProperty("spring.flyway.user"),
        env.getProperty("spring.flyway.password", "")); java.sql.Statement st = c.createStatement()) {
      for (String sql : new String[] {"UPDATE deal_copy SET volume_raw = 1 WHERE deal = " + deal, "UPDATE deal_copy SET login = login WHERE deal = " + deal,
          "DELETE FROM deal_copy WHERE deal = " + deal}) {
        assertThatThrownBy(() -> st.executeUpdate(sql)).as(sql).hasMessageContaining("deal_copy is append-only");
      }
    }

    assertThat(jdbc.queryForObject("SELECT volume_raw FROM deal_copy WHERE deal = ?", Long.class, deal)).isEqualTo(10_000L);
    assertThat(jdbc.update("UPDATE deal_calc SET calc_status = 'CALCULATED' WHERE deal = ? AND calc_status = 'PENDING'", deal)).isEqualTo(1);
  }
}
