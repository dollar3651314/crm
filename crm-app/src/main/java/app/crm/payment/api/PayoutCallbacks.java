package app.crm.payment.api;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 第 7 批 B7-3：恢复核对页要看"这张出金单在恢复后收到的 TopUP 回调"（R-43-02：待财务确认期间收到的回调只记、不改单，核对页给财务看）。
 * funds 模块只依赖 payment 的 api 包；实现在 {@code app.crm.payment.deposit.PayoutCallbacksImpl}。只读，不加锁、不写。
 */
public interface PayoutCallbacks {
  /**
   * 一条出金回调。
   *
   * @param receivedAtUtc 收到时刻（UTC）
   * @param handleResult provider_callback.handle_result（RESTORE_HELD = 待财务确认期间只记）
   * @param status 回调里 TopUP 写的状态（completed / rejected / failed / reviewing …；读不出为空）
   */
  record Callback(LocalDateTime receivedAtUtc, String callbackType, String handleResult, String status, String txid, String reason) {}

  /** 这些出金单从 since（UTC，含）起收到的回调，按单分组、每组按收到时刻从早到晚 */
  Map<Long, List<Callback>> since(List<Long> fundTxIds, LocalDateTime sinceUtc);

  /**
   * 同 {@link #since}，只查一张单、加锁读（FOR SHARE，「回调记录」层；规则 15 #12）：调用方已锁客户行，要在锁钱包、出金单之前调。
   * 走 fund_tx_id 外键索引，只锁这张单的回调行和两边的间隙
   */
  List<Callback> sinceLocked(long fundTxId, LocalDateTime sinceUtc);
}
