package app.crm.rebate.calc;

import app.crm.mtsync.api.MtSync;
import app.crm.rebate.contract.CommissionCalcFixture;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 契约 E 的造数口子（{@link CommissionCalcFixture}）：只造数，写 B5-2 自己的表（V37）——账号快照（经 mtsync 的 api）、归属段第一段、组段第一段、拉取游标。
 */
@Component
class CalcFixture implements CommissionCalcFixture {
  private final JdbcTemplate jdbc;
  private final MtSync mt;

  CalcFixture(JdbcTemplate jdbc, MtSync mt) {
    this.jdbc = jdbc;
    this.mt = mt;
  }

  @Override
  public void account(long login, long customerId, Long ibId, String group) {
    mt.upsertLocalAccount(login, customerId, null, group, 100, null);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'TEST', ?)",
        login, ibId, LocalDateTime.of(2026, 1, 1, 0, 0));
    jdbc.update("INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, NULL, ?, NULL, NULL)", login, group);
  }

  @Override
  public void cursorAt(Instant utc) {
    jdbc.update("INSERT INTO pull_cursor (stream, pulled_to_mt5_utc) VALUES ('DEAL', ?) AS n ON DUPLICATE KEY UPDATE pulled_to_mt5_utc = n.pulled_to_mt5_utc",
        LocalDateTime.ofInstant(utc, ZoneOffset.UTC));
  }
}
