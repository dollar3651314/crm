package app.crm.recon.internal;

import app.crm.common.time.ClockConfig;
import app.crm.recon.api.ReconDiffs;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link ReconDiffs} 的实现。按唯一键 {@code (server_day, party, diff_type, ref_no)} 一条语句"没有就插、有就只更新最后发现时间和次数"：
 * 不先查再插（两轮扫描并发时会撞键），也不先插再在撞键后另发 UPDATE（RR 下两边各拿共享锁再升级会死锁）。
 */
@Component
class ReconDiffRepo implements ReconDiffs {
  private static final Set<String> PARTIES = Set.of(PARTY_TOPUP, PARTY_MT5);

  private final JdbcTemplate jdbc;
  private final Clock clock;

  ReconDiffRepo(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  @Override
  public boolean record(NewDiff d) {
    Objects.requireNonNull(d, "diff");
    if (d.serverDay() == null) throw new IllegalArgumentException("差异的服务器日不能为空");
    if (d.party() == null || !PARTIES.contains(d.party())) throw new IllegalArgumentException("对账方只许 " + PARTIES);
    if (d.type() == null || d.type().isBlank() || d.type().length() > 32) throw new IllegalArgumentException("差异类型不能为空、最多 32 字");
    if (d.refNo() == null || d.refNo().isBlank() || d.refNo().length() > 128) throw new IllegalArgumentException("关联号不能为空、最多 128 字");
    if (d.partyAmountRaw() != null && d.partyAmountRaw().length() > 64) throw new IllegalArgumentException("对方金额原文最多 64 字");
    LocalDateTime now = ClockConfig.utc(clock);
    // 新插：影响 1 行；已有、更新了 last_seen / seen_count：影响 2 行（MySQL 的约定，seen_count 每次都变，所以不会是 0）
    int n = jdbc.update("INSERT INTO recon_diff (server_day, party, diff_type, ref_no, customer_id, fund_tx_id, crm_amount, party_amount,"
            + " party_amount_raw, detail, status, found_at_utc, last_seen_at_utc, seen_count, login, crm_volume_raw, party_volume_raw, ib_id)"
            + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?)"
            + " ON DUPLICATE KEY UPDATE last_seen_at_utc = ?, seen_count = seen_count + 1",
        d.serverDay(), d.party(), d.type(), d.refNo(), d.customerId(), d.fundTxId(), d.crmAmount(), d.partyAmount(), d.partyAmountRaw(),
        clip(d.detail(), 500), OPEN, now, now, d.login(), d.crmVolumeRaw(), d.partyVolumeRaw(), d.ibId(), now);
    return n == 1;
  }

  @Override
  public boolean beginAdjustment(long diffId, long customerId, long fundTxId) {
    return jdbc.update("UPDATE recon_diff SET status=?, adjustment_fund_tx_id=?"
        + " WHERE id=? AND customer_id=? AND status IN ('OPEN','PROCESSING')",
        WAITING_ADJUSTMENT, fundTxId, diffId, customerId) > 0;
  }

  @Override
  public void finishAdjustment(long diffId, long fundTxId) {
    jdbc.update("UPDATE recon_diff SET status=? WHERE id=? AND adjustment_fund_tx_id=? AND status=?",
        DONE, diffId, fundTxId, WAITING_ADJUSTMENT);
  }

  @Override
  public void reopenAdjustment(long fundTxId) {
    jdbc.update("UPDATE recon_diff SET status=?, adjustment_fund_tx_id=NULL WHERE adjustment_fund_tx_id=? AND status=?",
        OPEN, fundTxId, WAITING_ADJUSTMENT);
  }

  private static String clip(String s, int max) {
    if (s == null) return null;
    return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max));
  }
}
