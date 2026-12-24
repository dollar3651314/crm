package app.crm.restore.api;

import java.time.LocalDateTime;

/**
 * 恢复数据后 crm-app 第一次启动时的一次性转换（技术方案 8.7 续第 3、4 条；B7-2）：各模块实现，restore 模块在同一个事务里按 {@link #order} 依次调。
 * 只做条件更新（{@code WHERE status IN (…)}），不先读；做过的不会再做（restore_state.converted_at_utc 认领）。
 */
public interface RestoreConversion {
  /** 调用顺序（小的先做）：表顺序"出金 → 调账 → 划转"同 LockOrder */
  int order();

  /**
   * 做转换，返回改了多少行（写日志、审计用）。
   *
   * @param nowUtc 认领时刻
   */
  int convert(LocalDateTime nowUtc);
}
