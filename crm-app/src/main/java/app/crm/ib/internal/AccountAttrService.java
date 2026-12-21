package app.crm.ib.internal;

import app.crm.common.time.EffectiveTime;
import app.crm.ib.api.AccountAttrs;
import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** {@link AccountAttrs} 的实现：段左闭右开，生效时刻只经 {@link EffectiveTime}（B152 {@code arch/EffectiveTimeOnlyTest}），本类不自己取时间 */
@Component
class AccountAttrService implements AccountAttrs {
  private final JdbcTemplate jdbc;
  private final EffectiveTime effective;

  AccountAttrService(JdbcTemplate jdbc, EffectiveTime effective) {
    this.jdbc = jdbc;
    this.effective = effective;
  }

  @Override
  public boolean openFirst(long login, long ibId, LocalDateTime createdAtUtc) {
    Integer has = jdbc.queryForObject("SELECT COUNT(*) FROM account_attr_log WHERE login = ?", Integer.class, login);
    if (has != null && has > 0) return false;
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, NULL, NULL, 'OPEN', ?)",
        login, ibId, createdAtUtc);
    return true;
  }

  /** 在调用方（审批通过）的事务里；单独调时自己开一个（生效时刻要在事务里取） */
  @Override
  @Transactional
  public void reassign(long login, long ibId, String source) {
    EffectiveTime.Stamp at = effective.forReview();
    jdbc.update("UPDATE account_attr_log SET effective_to_mt5_utc = ? WHERE login = ? AND effective_to_mt5_utc IS NULL", at.mt5Utc(), login);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, ?, NULL, ?, ?)",
        login, ibId, at.mt5Utc(), source, at.crmAtUtc());
  }

  @Override
  public void reassignAt(long login, Long ibId, String source, EffectiveTime.Stamp at) {
    jdbc.update("UPDATE account_attr_log SET effective_to_mt5_utc = ? WHERE login = ? AND effective_to_mt5_utc IS NULL", at.mt5Utc(), login);
    jdbc.update("INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (?, ?, ?, NULL, ?, ?)",
        login, ibId, at.mt5Utc(), source, at.crmAtUtc());
  }
}
