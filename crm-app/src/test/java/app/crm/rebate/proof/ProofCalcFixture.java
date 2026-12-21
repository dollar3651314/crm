package app.crm.rebate.proof;

import app.crm.mtsync.api.MtSync;
import app.crm.rebate.contract.CommissionCalcFixture;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 契约 E 证明用（不合并）：契约测试的造数口子，写证明用的最小表（V36）。B5-2 外包按自己的表另写一个。 */
@Component
class ProofCalcFixture implements CommissionCalcFixture {
  private final JdbcTemplate jdbc;
  private final MtSync mt;

  ProofCalcFixture(JdbcTemplate jdbc, MtSync mt) {
    this.jdbc = jdbc;
    this.mt = mt;
  }

  @Override
  public void account(long login, long customerId, Long ibId, String group) {
    mt.upsertLocalAccount(login, customerId, null, group, 100, null);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, ?, NULL, NULL)", login, ibId);
    jdbc.update("INSERT INTO account_group_log (login, group_name, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (?, ?, NULL, NULL)", login, group);
  }

  @Override
  public void cursorAt(Instant utc) {
    LocalDateTime t = LocalDateTime.ofInstant(utc, ZoneOffset.UTC);
    if (jdbc.update("UPDATE pull_cursor SET cursor_utc = ? WHERE id = 1", t) == 0) jdbc.update("INSERT INTO pull_cursor (id, cursor_utc) VALUES (1, ?)", t);
  }
}
