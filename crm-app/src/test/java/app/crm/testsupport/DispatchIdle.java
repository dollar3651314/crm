package app.crm.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import app.crm.common.dispatch.AfterCommitDispatcher;
import java.time.Duration;

/**
 * crm-async-dispatch#1：出金发 TopUP、改杠杆发 MT5 改成提交后交给发送线程以后，用例在"审批 / 申请返回"和"看发送结果"之间等发送线程做完。
 * 只等、不改任何断言的值；20 秒还没做完算失败（发送线程卡住要红，不能悄悄往下走）。
 */
public final class DispatchIdle {
  private DispatchIdle() {}

  public static void await(AfterCommitDispatcher dispatcher) {
    try {
      assertThat(dispatcher.awaitIdle(Duration.ofSeconds(20))).as("发送线程 20 秒内做完交进来的发送").isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
