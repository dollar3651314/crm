package app.crm.payment.deposit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import app.crm.common.error.BizException;
import app.crm.common.monitor.JobRuns;
import app.crm.customer.api.Customers;
import app.crm.funds.api.FundTxService;
import app.crm.payment.topup.TopUpClient;
import app.crm.recon.api.ReconDiffs;
import app.crm.testsupport.MutableClock;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** crm-batch-b#1（#329 审查 🟡1）：入金补漏扫描开着时登记进"定时任务太久没跑成"；关着不登记。至少一个客户查成才算跑成 */
class JobRunsDepositTest {
  final MutableClock clock = new MutableClock(Instant.parse("2032-05-06T07:10:00Z"));
  final JobRuns runs = new JobRuns(clock);
  final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  final Customers customers = mock(Customers.class);
  final TopUpClient topup = mock(TopUpClient.class);

  TopUpReconScan scan(boolean enabled) {
    return new TopUpReconScan(jdbc, customers, mock(FundTxService.class), topup, mock(ReconDiffs.class), clock, enabled, runs, 21_600_000L, 60_000L);
  }

  @Test
  @DisplayName("关着：不登记（不会误报）")
  void disabled() {
    scan(false).run();
    assertThat(runs.jobs()).isEmpty();
  }

  @Test
  @DisplayName("开着：登记 6 小时一轮；TopUP 没配、所有客户都查失败不记；有一个客户查成、没有要查的客户记")
  void enabled() {
    TopUpReconScan s = scan(true);
    assertThat(runs.jobs()).extracting(JobRuns.Job::name, j -> j.interval().toHours()).containsExactly(org.assertj.core.groups.Tuple.tuple("TOPUP_RECON_SCAN", 6L));
    when(jdbc.queryForList(any(String.class), eq(Long.class))).thenReturn(List.of(1L, 2L));
    when(customers.get(anyLong())).thenAnswer(i -> new Customers.Customer(i.getArgument(0), "C" + i.getArgument(0), "a@b.c", "n", "CN", "ACTIVE", null, null, false, 0, null, null));
    when(topup.deposits(any())).thenThrow(new BizException(500, "TOPUP_URL_MISSING", "x"));
    s.run();
    assertThat(runs.lastOk("TOPUP_RECON_SCAN")).as("没配 TopUP").isEmpty();
    org.mockito.Mockito.reset(topup);
    when(topup.deposits(any())).thenThrow(new IllegalStateException("down"));
    s.run();
    assertThat(runs.lastOk("TOPUP_RECON_SCAN")).as("所有客户都查失败").isEmpty();
    assertThat(runs.lastBegin("TOPUP_RECON_SCAN")).as("crm-batch-b#1：出错的轮也记开始").contains(clock.instant());
    org.mockito.Mockito.reset(topup);
    when(topup.deposits("C1")).thenThrow(new IllegalStateException("down"));
    when(topup.deposits("C2")).thenReturn(JsonMapper.builder().build().createObjectNode());
    s.run();
    assertThat(runs.lastOk("TOPUP_RECON_SCAN")).as("有一个客户查成").contains(clock.instant());
    clock.advance(java.time.Duration.ofHours(6));
    when(jdbc.queryForList(any(String.class), eq(Long.class))).thenReturn(List.of());
    s.run();
    assertThat(runs.lastOk("TOPUP_RECON_SCAN")).as("没有要查的客户").contains(clock.instant());
  }
}
