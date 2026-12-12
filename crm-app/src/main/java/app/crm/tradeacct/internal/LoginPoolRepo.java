package app.crm.tradeacct.internal;

import app.crm.common.error.BizException;
import app.crm.tradeacct.api.LoginPool;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 号池实现：取号走当前业务事务（不另开 {@code REQUIRES_NEW}，符合硬要求）；
 * 单行 {@code FOR UPDATE SKIP LOCKED}，多线程各拿各的号，不排队在同一行上。
 */
@Component
public class LoginPoolRepo implements LoginPool {
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public LoginPoolRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  @Override
  @Transactional
  public long claimReserved() {
    List<Long> rows = jdbc.queryForList(
        "SELECT login FROM mt_login_pool p WHERE p.status = 'FREE' ORDER BY p.login LIMIT 1 FOR UPDATE OF p SKIP LOCKED", Long.class);
    if (rows.isEmpty()) {
      throw new BizException(503, "POOL_EXHAUSTED", "MT5 开户号池已用完，停止自动开户并告警超管");
    }
    long login = rows.get(0);
    int n = jdbc.update("UPDATE mt_login_pool SET status = 'RESERVED', reserved_at = ?, updated_at = ? WHERE login = ? AND status = 'FREE'",
        now(), now(), login);
    if (n != 1) throw new BizException(409, "POOL_CLAIM_CONFLICT", "并发取号冲突，请重试");
    return login;
  }

  @Override
  @Transactional
  public void markSent(long login) {
    transition(login, RESERVED, SENT, "sent_at", null);
  }

  @Override
  @Transactional
  public void markUsed(long login) {
    int n = jdbc.update("UPDATE mt_login_pool SET status = 'USED', used_at = ?, updated_at = ? WHERE login = ? AND status IN ('SENT','RESERVED')",
        now(), now(), login);
    if (n != 1) throw new BizException(409, "POOL_STATE_CONFLICT", "号池状态不是 SENT/RESERVED，不能标记已用：" + login);
  }

  @Override
  @Transactional
  public void markVoid(long login, String reason) {
    transitionReason(login, "VOID", reason);
  }

  @Override
  @Transactional
  public void markUnknown(long login, String reason) {
    transitionReason(login, UNKNOWN, reason);
  }

  private void transition(long login, String from, String to, String stamp, String reason) {
    String sql = "UPDATE mt_login_pool SET status = ?, " + stamp + " = ?, updated_at = ? WHERE login = ? AND status = ?";
    int n = jdbc.update(sql, to, now(), now(), login, from);
    if (n != 1) throw new BizException(409, "POOL_STATE_CONFLICT", "号池状态不是 " + from + "：" + login);
  }

  private void transitionReason(long login, String to, String reason) {
    int n = jdbc.update("UPDATE mt_login_pool SET status = ?, void_reason = ?, updated_at = ? WHERE login = ? AND status IN ('RESERVED','SENT')",
        to, reason == null || reason.isBlank() ? null : reason.substring(0, Math.min(64, reason.length())), now(), login);
    if (n != 1) throw new BizException(409, "POOL_STATE_CONFLICT", "号池状态不是 RESERVED/SENT，不能转 " + to + "：" + login);
  }

  @Override
  public Map<String, Long> counts() {
    Map<String, Long> out = new LinkedHashMap<>();
    for (String s : List.of(FREE, RESERVED, SENT, USED, VOID, UNKNOWN)) out.put(s, 0L);
    jdbc.query("SELECT status, COUNT(*) c FROM mt_login_pool GROUP BY status", (rs) -> {
      out.put(rs.getString("status"), rs.getLong("c"));
    });
    return out;
  }
}
