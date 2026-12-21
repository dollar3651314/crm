package app.crm.mtsync.internal;

import app.crm.common.time.ClockSamples;
import app.crm.mtsync.api.GatewayResult;
import app.crm.mtsync.api.MtGatewayClient;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * 时钟取样（技术方案 10.5"取样"；第 5 批派工前我方先给，Q2 A）：每分钟经网关调一次 {@code time/server}（网关白名单已有，
 * mt-gateway {@code application.yml} 第 32 行），记下 crm 时钟的发出 t1、收到 t2 和 MT5 返回的墙上时间，交给 common 的 {@link ClockSamples#record}。
 * 一次失败不重试，下一分钟再取；测试 profile 里不自己跑（用例手动调 {@link #sampleOnce}）。
 * 每次取样之后（取样失败也照样）按样本判一次时钟告警（{@link ClockAlerts}，B147：10 分钟没新样本、偏差 &gt; 60 秒、相邻两次变化 &gt; 30 秒）。
 */
@Component
class ClockSampleJob {
  private static final Logger log = LoggerFactory.getLogger(ClockSampleJob.class);
  private final MtGatewayClient gateway;
  private final ClockSamples samples;
  private final Clock clock;
  private final ClockAlerts alerts;

  ClockSampleJob(MtGatewayClient gateway, ClockSamples samples, Clock clock, ClockAlerts alerts) {
    this.gateway = gateway;
    this.samples = samples;
    this.clock = clock;
    this.alerts = alerts;
  }

  @Scheduled(fixedDelayString = "${crm.mt.clock-sample-ms:60000}", initialDelayString = "${crm.mt.clock-sample-initial-delay-ms:15000}")
  void run() {
    try {
      sampleOnce();
    } catch (RuntimeException e) {
      log.warn("时钟取样失败（下一分钟再取）：{}", e.getMessage());
    }
    try {
      alerts.check();
    } catch (RuntimeException e) {
      log.warn("时钟告警判断失败（下一分钟再判）：{}", e.getMessage());
    }
  }

  /** 取一次样：网关不通、MT5 没返回 Time 时抛异常；往返超过 2 秒等被丢掉的返回空 */
  Optional<ClockSamples.Sample> sampleOnce() {
    Instant t1 = Instant.now(clock);
    GatewayResult r = gateway.call("time/server", Map.of());
    Instant t2 = Instant.now(clock);
    if (!r.done() || r.answer() == null) throw new IllegalStateException("time/server 没有成功返回：" + r.outcome() + (r.retcode() == null ? "" : "/" + r.retcode()));
    JsonNode time = field(r.answer(), "Time");
    if (time == null || !time.canConvertToLong()) throw new IllegalStateException("time/server 没有返回 Time");
    JsonNode tz = field(r.answer(), "TimeZone");
    Integer tzMinutes = tz != null && tz.canConvertToInt() ? tz.asInt() : null;
    return samples.record(t1, t2, time.asLong(), tzMinutes);
  }

  /** 键名大小写都认：模拟器首字母大写，真实 MT5 常见小写（同 GatewayMtDirectory） */
  private static JsonNode field(JsonNode a, String name) {
    if (a.has(name)) return a.get(name);
    String lower = Character.toLowerCase(name.charAt(0)) + name.substring(1);
    return a.has(lower) ? a.get(lower) : null;
  }
}
