package app.crm.funds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.common.monitor.JobRuns;
import app.crm.funds.transfer.AccountTransferService;
import app.crm.funds.transfer.TransferJobs;
import app.crm.funds.transfer.TransferService;
import app.crm.funds.withdraw.WithdrawalPayoutJob;
import app.crm.funds.withdraw.WithdrawalPayoutService;
import app.crm.restore.api.RestoreGate;
import app.crm.testsupport.MutableClock;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** crm-batch-b#1：出金付款三个、划转两个定时任务登记进"定时任务太久没跑成"，跑成一轮记一次；这一轮出错（任务自己接住、只记日志）不记 */
class JobRunsFundsTest {
  final MutableClock clock = new MutableClock(Instant.parse("2032-05-06T07:10:00Z"));
  final JobRuns runs = new JobRuns(clock);

  @Test
  @DisplayName("出金付款：重发、补发、查询各登记一个；出错不记，跑成记")
  void payout() {
    WithdrawalPayoutService s = mock(WithdrawalPayoutService.class);
    WithdrawalPayoutJob job = new WithdrawalPayoutJob(s, runs, 60_000L, 30_000L, 60_000L, 45_000L, 300_000L, 60_000L);
    assertThat(runs.jobs()).extracting(JobRuns.Job::name).containsExactly("WITHDRAW_PAYOUT_QUERY", "WITHDRAW_PAYOUT_REDISPATCH", "WITHDRAW_PAYOUT_RETRY");
    when(s.retryWaiting()).thenThrow(new IllegalStateException("x"));
    when(s.redispatchRound()).thenThrow(new IllegalStateException("x"));
    when(s.queryRound()).thenThrow(new IllegalStateException("x"));
    job.retry();
    job.redispatch();
    job.query();
    for (JobRuns.Job j : runs.jobs()) assertThat(runs.lastOk(j.name())).as(j.name()).isEmpty();
    // crm-batch-b#1：出错的轮也记"开始"（运行监控据此分"每轮出错"和"卡住"）
    for (JobRuns.Job j : runs.jobs()) assertThat(runs.lastBegin(j.name())).as(j.name()).contains(clock.instant());
    org.mockito.Mockito.reset(s);
    job.retry();
    job.redispatch();
    job.query();
    for (JobRuns.Job j : runs.jobs()) assertThat(runs.lastOk(j.name())).as(j.name()).contains(clock.instant());
  }

  @Test
  @DisplayName("划转：两个任务登记；出错不记，跑成记；恢复待确认跳过也算跑成（另有提醒）")
  void transfer() {
    TransferService t = mock(TransferService.class);
    AccountTransferService a = mock(AccountTransferService.class);
    RestoreGate g = mock(RestoreGate.class);
    TransferJobs job = new TransferJobs(t, a, g, runs, 60_000L, 60_000L, 300_000L, 60_000L);
    assertThat(runs.jobs()).extracting(JobRuns.Job::name).containsExactly("TRANSFER_STALE_SCAN", "TRANSFER_UNKNOWN_QUERY");
    when(t.markStaleUnknown()).thenThrow(new IllegalStateException("x"));
    when(t.resolveUnknown()).thenThrow(new IllegalStateException("x"));
    job.markStale();
    job.queryUnknown();
    assertThat(runs.lastOk("TRANSFER_STALE_SCAN")).isEmpty();
    assertThat(runs.lastOk("TRANSFER_UNKNOWN_QUERY")).isEmpty();
    assertThat(runs.lastBegin("TRANSFER_STALE_SCAN")).contains(clock.instant());
    assertThat(runs.lastBegin("TRANSFER_UNKNOWN_QUERY")).contains(clock.instant());
    // 正常路径（#329 审查 🟡3：以前只测了恢复待确认跳过那条）：不再出错 → 跑成记
    org.mockito.Mockito.reset(t);
    job.markStale();
    job.queryUnknown();
    assertThat(runs.lastOk("TRANSFER_STALE_SCAN")).contains(clock.instant());
    assertThat(runs.lastOk("TRANSFER_UNKNOWN_QUERY")).contains(clock.instant());
    clock.advance(java.time.Duration.ofSeconds(60));
    when(g.pending()).thenReturn(true);
    job.markStale();
    job.queryUnknown();
    assertThat(runs.lastOk("TRANSFER_STALE_SCAN")).contains(clock.instant());
    assertThat(runs.lastOk("TRANSFER_UNKNOWN_QUERY")).contains(clock.instant());
  }
}
