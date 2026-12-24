package app.crm.funds.contract;

import app.crm.restore.api.RestoreConversion;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第 7 批 B7-2：用例里跑恢复后的启动转换（同 RestoreStartup：按 order、一个事务），但只留下本用例客户的改动。
 * 转换是整表的条件更新，测试库里别的用例留下的出金 / 调账 / 划转单也会被改成待财务确认或打待核对，之后别的用例审批它们会走到待财务确认、
 * 按跑的先后时红时绿（#150 第 2 轮自查）。所以转换前记下别的客户可能被改到的行，转换后原样改回。
 */
public final class ScopedRestoreConversion {
  private ScopedRestoreConversion() {}

  static final String TYPES = "('WITHDRAW','ADJUSTMENT','WALLET_TO_MT5','MT5_TO_WALLET','TRANSFER_CHILD')";

  /** 别的客户可能被转换改到的行：id → [status, restore_check, updated_at] */
  public static Map<Long, Object[]> snapshotOthers(JdbcTemplate jdbc, long... keep) {
    String notIn = keep.length == 0 ? "" : " AND customer_id NOT IN (" + Arrays.stream(keep).mapToObj(String::valueOf).collect(Collectors.joining(",")) + ")";
    return jdbc.query("SELECT id, status, restore_check, updated_at FROM fund_tx WHERE type IN " + TYPES + notIn, rs -> {
      Map<Long, Object[]> m = new java.util.HashMap<>();
      while (rs.next()) m.put(rs.getLong(1), new Object[] {rs.getString(2), rs.getString(3), rs.getTimestamp(4)});
      return m;
    });
  }

  /** 把别的客户的行改回转换前（只改真被改过的） */
  public static void restoreOthers(JdbcTemplate jdbc, Map<Long, Object[]> before) {
    List<Object[]> args = before.entrySet().stream()
        .map(e -> new Object[] {e.getValue()[0], e.getValue()[1], (Timestamp) e.getValue()[2], e.getKey(), e.getValue()[0], e.getValue()[1]}).toList();
    jdbc.batchUpdate("UPDATE fund_tx SET status = ?, restore_check = ?, updated_at = ? WHERE id = ? AND (status <> ? OR NOT (restore_check <=> ?))", args);
  }

  /** 在调用方给的事务里按 order 转换一次（同 RestoreStartup#convert） */
  public static void convertAll(List<RestoreConversion> conversions) {
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    conversions.stream().sorted(Comparator.comparingInt(RestoreConversion::order)).forEach(c -> c.convert(now));
  }
}
