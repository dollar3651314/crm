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
 * 有了新的成功记录 → 自动关（见下）。起算点取"最近一次成功跑完"和"这个进程第一轮定时同步该跑的时刻（启动 + {@code crm.mt.sync-initial-delay-ms}）"里晚的那个：
 * 刚重启时第一轮还没轮到，不误报；重启后第一轮起一直失败，照样 45 分钟后报。
 * <p>兜底（crm-sync-stale#2，#277 审查 🟡1）：上面的起算点每次重启都重算，测试服重启间隔短于"首轮 + 45 分钟"、同步又每次都失败（比如网关配错）时永远报不出来。
 * 所以另加一条不受重启影响的：最近一次成功早于 {@code crm.monitor.sync-stale-max-ms}（默认 3 小时；一次都没成功过也算），<b>并且</b>这个进程启动后已经至少失败过一轮
 * → 直接报。刚重启、还没跑过一轮的不报（不知道这次能不能成）。
 * <p>自动关只看"真的恢复"：最近 {@link #limit()} 内有一次成功；重启后还没跑出结果时，已开着的提醒留着（不因重启关了再开）。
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
  /** 兜底：最近一次成功早于这么久、这个进程又已经失败过 → 不等起算点，直接报 */
  private final Duration maxAge;
  /** 这个进程从什么时候开始算（构造时的时钟；用例用 {@link #startedAt} 模拟重启） */
  private volatile Instant started;

  SyncStaleCheck(MonitorRules rules, MtSync sync, MtGatewayClient gateway, Clock clock, @Value(MtSync.POLL_MS) long pollMs,
      @Value(MtSync.INITIAL_DELAY_MS) long initialDelayMs, @Value("${crm.monitor.sync-stale-max-ms:10800000}") long maxAgeMs) {
    this.rules = rules;
    this.sync = sync;
    this.gateway = gateway;
    this.clock = clock;
    this.poll = Duration.ofMillis(pollMs);
    this.initialDelay = Duration.ofMillis(initialDelayMs);
    this.maxAge = Duration.ofMillis(maxAgeMs);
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

  /** 兜底的"最近一次成功早于多久" */
  Duration maxAge() {
    return maxAge;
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
    // 兜底：重启多频繁都算——最近一次成功早于 maxAge（没成功过也算），且本进程启动后已经失败过一轮
    boolean old = lastOk.map(t -> Duration.between(t, now).compareTo(maxAge) > 0).orElse(true);
    boolean backstop = old && sync.failedSince(LocalDateTime.ofInstant(started, ZoneOffset.UTC));
    if (since.compareTo(limit()) <= 0 && !backstop) {
      // 只有真的恢复（最近 45 分钟内成功过一次）才关；刚重启、还没跑出结果的不关，免得每次重启都关了再开
      if (lastOk.filter(t -> Duration.between(t, now).compareTo(limit()) <= 0).isPresent()) rules.off(T_SYNC_STALE, OBJECT);
      return;
    }
    // 正文写"已经多久没成功"：有过成功就从那次算（真实时长，重启不清零）。
    // 从没成功过时不写分钟数（crm-batch-b#1，#280 审查 🟡1：以前拿起算点算，首轮失败报"0 分钟"、首轮前手动同步失败报"-57 分钟"），原因也分开写
    long limitMin = limit().toMinutes();
    boolean early = backstop && since.compareTo(limit()) <= 0;
    String titleZh;
    String titleEn;
    String headZh;
    String headEn;
    if (lastOk.isPresent()) {
      long ageMin = Duration.between(lastOk.get(), now).toMinutes();
      String t = LocalDateTime.ofInstant(lastOk.get(), ZoneOffset.UTC).withNano(0) + " UTC";
      titleZh = "MT5 账号同步超过 " + limitMin + " 分钟没成功";
      titleEn = "MT5 account sync has not succeeded for over " + limitMin + " minutes";
      headZh = "MT5 账号同步（每 " + poll.toMinutes() + " 分钟一轮）已经 " + ageMin + " 分钟没有成功（阈值 " + CYCLES + " 轮 = " + limitMin + " 分钟）"
          + (early ? "（服务近期重启过，但上次成功已超过 " + maxAge.toHours() + " 小时、重启后同步又失败了）" : "") + "，最近一次成功：" + t;
      headEn = "MT5 account sync (every " + poll.toMinutes() + " minutes) has not succeeded for " + ageMin + " minutes (threshold " + CYCLES + " runs = " + limitMin + " minutes)"
          + (early ? " (the service restarted recently, but the last success is over " + maxAge.toHours() + " hours old and sync has failed again since)" : "") + "; last success: " + t;
    } else {
      titleZh = "MT5 账号同步从没成功过";
      titleEn = "MT5 account sync has never succeeded";
      headZh = "MT5 账号同步（每 " + poll.toMinutes() + " 分钟一轮）从没成功过"
          + (early ? "（服务启动后的同步已经失败过）" : "（第一轮该跑的时刻之后超过 " + limitMin + " 分钟（" + CYCLES + " 轮）还没成功）");
      headEn = "MT5 account sync (every " + poll.toMinutes() + " minutes) has never succeeded"
          + (early ? " (sync has already failed since the service started)" : " (no success within " + limitMin + " minutes (" + CYCLES + " runs) after the first scheduled run)");
    }
    rules.on(T_SYNC_STALE, OBJECT, MonitorRules.OPS, new MonitorRules.Text(titleZh, titleEn,
        headZh + "。客户的余额、杠杆、组在 crm 里会是旧的，MT5 上的外部改动也发现不了。请到后台 MT5 基础信息 › 同步记录看失败原因，检查 mt-gateway 和网关提醒；修好后点“立即同步”，成功后这条提醒自动关闭。",
        headEn + ". Balances, leverage and groups in crm are stale and external changes on MT5 go unnoticed."
            + " Check the failure reason under MT5 reference › Sync runs and the mt-gateway; after fixing, click Sync now. This alert closes itself after a successful sync."));
  }
}
