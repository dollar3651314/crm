package app.crm.payment.deposit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.util.function.LongConsumer;

/**
 * 测试用：给 {@link TopUpCallbackService} 的 spy 装"插占位回调记录之前"的钩子（{@code insertPending} 是包内方法，只能在这个包里打桩）。
 * 钩子在调用方事务里、插之前跑，参数是客户号（TopUpMakeupTest 的闸门：#194 复审 🟡1 的"两位客户补单同时做"）。
 */
public final class InsertPendingHook {
  private InsertPendingHook() {}

  public static void install(TopUpCallbackService spy, LongConsumer beforeInsert) {
    doAnswer(inv -> {
      beforeInsert.accept(inv.<Long>getArgument(2));
      return inv.callRealMethod();
    }).when(spy).insertPending(any(), any(), anyLong(), any(), any(), any(), any(), any(), any());
  }
}
