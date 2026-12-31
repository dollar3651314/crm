package app.crm.monitor.internal;

import app.crm.mtsync.api.MtGatewayClient;
import app.crm.mtsync.api.MtSync;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 监控项"MT5 账号同步太久没成功"（crm-sync-stale#1，测试经理 🟡19：测试服 12-30 起没再同步过，没有任何告警）。
 * <p>判法：超过 {@link #CYCLES} 个同步周期（{@code crm.mt.sync-poll-ms}，默认 15 分钟 → 45 分钟）没有一次成功同步 → 高级提醒发运营（同"网关断开"，提醒邮箱 MT5 类）；
 * 有了新的成功记录 → 自动关。起算点取"最近一次成功跑完"和"这个进程第一轮定时同步该跑的时刻（启动 + {@code crm.mt.sync-initial-delay-ms}）"里晚的那个：
 * 刚重启时第一轮还没轮到，不误报；重启后第一轮起一直失败，照样 45 分钟后报。
 * <p>没配网关（本机、演示）不判、不提醒（同"网关断开"）。去重和"被人处理掉、还没恢复 → 下一个小时再提醒"走 {@link MonitorRules}。由 {@link MonitorJob} 每分钟调一次。
 */
@Component
class SyncStaleCheck {
  private static final Logger log = LoggerFactory.getLogger(SyncStaleCheck.class);
  static final String T_SYNC_STALE = "MON_MT_SYNC";
  static final String OBJECT = "MT5_SYNC";
  /** 连着这么多个同步周期没成功 → 提醒 */
  static final int CYCLES = 3;

  private final MonitorRules rules;
  private final MtSync sync;
  private final MtGatewayClient gateway;
  private final Clock clock;
  private final Duration poll;
  private final Duration initialDelay;
  /** 这个进程从什么时候开始算（构造时的时钟；用例用 {@link #startedAt} 模拟重启） */
  private volatile Instant started;

  SyncStaleCheck(MonitorRules rules, MtSync sync, MtGatewayClient gateway, Clock clock, @Value(MtSync.POLL_MS) long pollMs,
      @Value(MtSync.INITIAL_DELAY_MS) long initialDelayMs) {
    this.rules = rules;
    this.sync = sync;
    this.gateway = gateway;
    this.clock = clock;
    this.poll = Duration.ofMillis(pollMs);
    this.initialDelay = Duration.ofMillis(initialDelayMs);
    this.started = clock.instant();
  }

  /** 用例模拟"进程在这一刻启动" */
  void startedAt(Instant at) {
    this.started = at;
  }

  /** 允许多久没成功：周期 × {@link #CYCLES} */
  Duration limit() {
    return poll.multipliedBy(CYCLES);
  }

  /** 这个进程第一轮定时同步该跑的时刻 */
  Instant firstRunDue() {
    return started.plus(initialDelay);
  }

  void runOnce() {
    try {
      check(gateway.configured());
    } catch (RuntimeException e) {
      log.error("运行监控：MT5 同步这一项这一轮出错（下一轮再判）：{}", e.toString(), e);
    }
  }

  void check(boolean configured) {
    if (!configured) {
      rules.off(T_SYNC_STALE, OBJECT);
      return;
    }
    Instant now = clock.instant();
    Optional<Instant> lastOk = sync.lastOkAt().map(t -> t.toInstant(ZoneOffset.UTC));
    Instant from = lastOk.filter(t -> t.isAfter(firstRunDue())).orElse(firstRunDue());
    Duration since = Duration.between(from, now);
    if (since.compareTo(limit()) <= 0) {
      rules.off(T_SYNC_STALE, OBJECT);
      return;
    }
    String last = lastOk.map(t -> LocalDateTime.ofInstant(t, ZoneOffset.UTC).withNano(0) + " UTC").orElse("从没成功过");
    String lastEn = lastOk.map(t -> LocalDateTime.ofInstant(t, ZoneOffset.UTC).withNano(0) + " UTC").orElse("never");
    long limitMin = limit().toMinutes();
    rules.on(T_SYNC_STALE, OBJECT, MonitorRules.OPS, new MonitorRules.Text("MT5 账号同步超过 " + limitMin + " 分钟没成功", "MT5 account sync has not succeeded for over " + limitMin + " minutes",
        "MT5 账号同步（每 " + poll.toMinutes() + " 分钟一轮）已经 " + since.toMinutes() + " 分钟没有成功（阈值 " + CYCLES + " 轮 = " + limitMin + " 分钟），最近一次成功：" + last
            + "。客户的余额、杠杆、组在 crm 里会是旧的，MT5 上的外部改动也发现不了。请到后台 MT5 基础信息 › 同步记录看失败原因，检查 mt-gateway 和网关提醒；修好后点“立即同步”，成功后这条提醒自动关闭。",
        "MT5 account sync (every " + poll.toMinutes() + " minutes) has not succeeded for " + since.toMinutes() + " minutes (threshold " + CYCLES + " runs = " + limitMin
            + " minutes); last success: " + lastEn + ". Balances, leverage and groups in crm are stale and external changes on MT5 go unnoticed."
            + " Check the failure reason under MT5 reference › Sync runs and the mt-gateway; after fixing, click Sync now. This alert closes itself after a successful sync."));
  }
}
