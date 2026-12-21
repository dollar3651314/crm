package app.crm.mtsync.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import app.crm.common.time.ClockSamples;
import app.crm.common.time.ServerTime;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.json.JsonMapper;

/** 时钟取样定时任务（技术方案 10.5"取样"；第 5 批派工前）：调网关 time/server，把 t1、t2、Time、TimeZone 交给 ClockSamples；失败不重试。 */
class ClockSampleJobTest {
  static final JsonMapper JSON = JsonMapper.builder().build();
  final MtGatewayClient gateway = mock(MtGatewayClient.class);
  final ClockSamples samples = mock(ClockSamples.class);
  final Instant now = Instant.parse("2026-12-09T08:00:00Z");
  final ClockAlerts alerts = mock(ClockAlerts.class);
  final ClockSampleJob job = new ClockSampleJob(gateway, samples, Clock.fixed(now, ZoneOffset.UTC), alerts);

  static GatewayResult done(String answer) {
    return new GatewayResult("DONE", "0 Done", JSON.readTree(answer), true, false);
  }

  @Test
  @DisplayName("取一次样：调 time/server（参数空），Time（墙上时间秒数）、TimeZone（分钟）原样交给 ClockSamples.record，t1、t2 取 crm 时钟；小写键名也认")
  void 取样() {
    long time = ServerTime.toMt5Seconds(now.plusSeconds(3));
    when(gateway.call("time/server", Map.of())).thenReturn(done("{\"Time\":" + time + ",\"TimeZone\":120,\"Rule\":\"NY_PLUS_7\"}"));
    ClockSamples.Sample s = new ClockSamples.Sample(null, 0, 3000);
    when(samples.record(now, now, time, 120)).thenReturn(Optional.of(s));
    assertThat(job.sampleOnce()).contains(s);
    when(gateway.call("time/server", Map.of())).thenReturn(done("{\"time\":" + time + "}"));
    job.sampleOnce();
    verify(samples).record(now, now, time, null);
  }

  @Test
  @DisplayName("网关没成功、没有 Time → 抛异常、不记；定时入口吞掉异常只记日志（下一分钟再取，不重试）")
  void 失败不记() {
    when(gateway.call("time/server", Map.of())).thenReturn(new GatewayResult("FAILED", "6 Network", null, true, false));
    assertThatThrownBy(job::sampleOnce).isInstanceOf(IllegalStateException.class);
    when(gateway.call("time/server", Map.of())).thenReturn(done("{\"TimeZone\":120}"));
    assertThatThrownBy(job::sampleOnce).isInstanceOf(IllegalStateException.class);
    when(gateway.call(eq("time/server"), any())).thenThrow(new IllegalStateException("网关连不上"));
    job.run();
    verify(samples, never()).record(any(), any(), anyLong(), any());
  }

  @Test
  @DisplayName("B147：每次取样之后判一次时钟告警，取样失败也照样判（10 分钟没新样本要能报出来）；告警判断出错不影响下一分钟")
  void 取样后判告警() {
    when(gateway.call(eq("time/server"), any())).thenThrow(new IllegalStateException("网关连不上"));
    job.run();
    verify(alerts, times(1)).check();
    long time = ServerTime.toMt5Seconds(now);
    doReturn(done("{\"Time\":" + time + "}")).when(gateway).call(eq("time/server"), any());
    when(alerts.check()).thenThrow(new IllegalStateException("库连不上"));
    job.run();
    verify(samples).record(now, now, time, null);
    verify(alerts, times(2)).check();
  }

  @Test
  @DisplayName("每分钟一次（10.5），间隔和首次延迟可配（测试 profile 设 1 小时，不自己跑）")
  void 每分钟() throws Exception {
    Scheduled s = ClockSampleJob.class.getDeclaredMethod("run").getAnnotation(Scheduled.class);
    assertThat(s.fixedDelayString()).isEqualTo("${crm.mt.clock-sample-ms:60000}");
    assertThat(s.initialDelayString()).isEqualTo("${crm.mt.clock-sample-initial-delay-ms:15000}");
  }
}
