package app.crm.restore.api;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 恢复数据的闸门（第 7 批 B7-1，技术方案 8.7 续第 2 条、R-43-01）：{@code restore.pending} 为真时，每个动钱出口先停（B7-2 起各出口接这里）。
 * <p>{@code restore_state} 只由服务器命令改（{@code crm restore} 导入备份后、启动应用前用 SQL 写；确认在 B7-4）。这里只读、不加锁：
 * 改它的只有服务器命令，应用里没有写 pending 的路径。
 */
public interface RestoreGate {
  /** 恢复数据待确认（restore.pending）：为真时出金不发、调账 / 划转停在待发、夜间链不启动（B7-2） */
  boolean pending();

  /** 当前恢复状态；从没恢复过 = 空 */
  Optional<State> state();

  /**
   * 恢复状态（一行）。时刻都是 UTC。
   *
   * @param restoredAtUtc 恢复命令执行时刻（R-43-03 的 24 小时从这里算）
   * @param restorePointUtc 恢复点（本批 = 备份时刻，Q7）
   * @param convertedAtUtc 启动后一次性转换做完的时刻，空 = 还没做
   */
  record State(boolean pending, LocalDateTime restoredAtUtc, LocalDateTime restorePointUtc, LocalDateTime convertedAtUtc, LocalDateTime confirmedAtUtc,
      String operator, String ackText, String backupFile) {}
}
