package app.crm.rebate.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.common.monitor.JobRuns;
import app.crm.rebate.api.CommissionCalcOps;
import app.crm.rebate.api.SettlementOps;
import app.crm.testsupport.MutableClock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-batch-b#1：算佣、预建日闸两个定时任务登记进"定时任务太久没跑成"，跑成一轮记一次；这一轮出错（任务自己接住、只记日志）不记 */
class JobRunsRebateTest {
  final MutableClock clock = new MutableClock(Instant.parse("2032-05-06T07:10:00Z"));
  final JobRuns runs = new JobRuns(clock);

  @Test
  @DisplayName("算佣：登记名字和间隔；跑成（含时钟暂停、别的实例在跑）记一次，抛异常不记")
  void calc() {
    CommissionCalcOps ops = mock(CommissionCalcOps.class);
    CommissionCalcJob job = new CommissionCalcJob(ops, runs, 300_000L, 60_000L);
    assertThat(runs.jobs()).extracting(JobRuns.Job::name, JobRuns.Job::interval).containsExactly(org.assertj.core.groups.Tuple.tuple("COMMISSION_CALC", Duration.ofMinutes(5)));
    when(ops.runRound()).thenThrow(new IllegalStateException("x"));
    job.run();
    assertThat(runs.lastOk("COMMISSION_CALC")).isEmpty();
    assertThat(runs.lastBegin("COMMISSION_CALC")).as("crm-batch-b#1：出错的轮也记开始").contains(clock.instant());
    for (CommissionCalcOps.Outcome o : CommissionCalcOps.Outcome.values()) {
      org.mockito.Mockito.reset(ops);
      when(ops.runRound()).thenReturn(new CommissionCalcOps.Round(o, 0, 0));
      clock.set(clock.instant().plusSeconds(60));
      job.run();
      assertThat(runs.lastOk("COMMISSION_CALC")).as(o.name()).contains(clock.instant());
    }
  }

  @Test
  @DisplayName("预建日闸：跑成记一次，抛异常不记")
  void settlement() {
    SettlementOps ops = mock(SettlementOps.class);
    SettlementJob job = new SettlementJob(ops, runs, 60_000L, 60_000L);
    org.mockito.Mockito.doThrow(new IllegalStateException("x")).when(ops).prepareGates();
    job.run();
    assertThat(runs.lastOk("SETTLEMENT_GATES")).isEmpty();
    assertThat(runs.lastBegin("SETTLEMENT_GATES")).as("crm-batch-b#1：出错的轮也记开始").contains(clock.instant());
    org.mockito.Mockito.reset(ops);
    job.run();
    assertThat(runs.lastOk("SETTLEMENT_GATES")).contains(clock.instant());
  }
}
