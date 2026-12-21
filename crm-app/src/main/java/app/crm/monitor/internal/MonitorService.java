package app.crm.monitor.internal;

import app.crm.common.monitor.MonitorCounts;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.EffectiveTime;
import app.crm.funds.api.FundsHealth;
import app.crm.mtsync.api.MtGatewayClient;
import app.crm.notify.api.MailHealth;
import app.crm.rebate.api.RebateHealth;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 每分钟一轮的运行监控（第 6 批 B6-7，技术方案 13.7、4.9 运行监控）：每一项按阈值判，成立 → 提醒（{@link MonitorRules#on}），不成立 → 自动关（{@link MonitorRules#off}）。
 * 阈值写在这里（13.7 的数）；用例用可设定时钟测每个阈值两侧。磁盘不在这一轮：{@code crm update} 每分钟查了报进来（{@link #disk}）。
 * 每一项单独 try：一项出错不影响别的项。
 */
@Component
class MonitorService {
  private static final Logger log = LoggerFactory.getLogger(MonitorService.class);

  /** 网关和 MT5 断开超过这么久 → 高级 */
  static final Duration GATEWAY_DOWN = Duration.ofMinutes(2);
  /** 成交同步落后超过这么久（MT5 现在 − 游标）→ 高级 */
  static final Duration SYNC_LAG = Duration.ofMinutes(10);
  /** 出金付款异常最老一张超过这么久 → 高级 */
  static final Duration PAYOUT_OLDEST = Duration.ofMinutes(30);
  /** TopUP 回调验签失败一小时达到这么多次 → 高级 */
  static final long SIG_FAILS = 5;
  /** 磁盘用量达到这个百分比 → 中级 */
  static final int DISK_PERCENT = 70;
  /** 最近连着这么多封信最终失败 → 高级 + 超管待办 */
  static final int MAIL_FAILS = 5;
  /** 一小时内被限流（429）拦下的验证码、登录请求合计达到这么多 → 中级 */
  static final long RL_TOTAL = 200;
  /** 同一 IP / 网段一小时被拦达到这么多 → 中级 */
  static final long RL_PER_SOURCE = 50;
  /** 计数和名额留几天 */
  static final int KEEP_DAYS = 8;

  static final String T_GATEWAY = "MON_GATEWAY";
  static final String T_SYNC = "MON_SYNC_LAG";
  static final String T_PAYOUT = "MON_PAYOUT";
  static final String T_SIG = "MON_TOPUP_SIG";
  static final String T_DISK = "MON_DISK";
  static final String T_MAIL = "MON_MAIL_FAIL";
  static final String T_RL = "MON_RATE_LIMIT";

  /** 计数的种类（记数的地方：TopUpCallbackService、ApiExceptionHandler） */
  static final String C_SIG = MonitorCounts.TOPUP_SIG_FAIL;
  static final String C_RL = MonitorCounts.RL429;
  static final String C_RL_IP = MonitorCounts.RL429_IP;
  static final String C_RL_NET = MonitorCounts.RL429_NET;

  private final MonitorRules rules;
  private final MonitorCounts counts;
  private final MtGatewayClient gateway;
  private final RebateHealth rebate;
  private final FundsHealth funds;
  private final MailHealth mail;
  private final EffectiveTime effective;
  private final Clock clock;
  /** 这个实例看到网关断开的起点（只在内存里；重启后从下一次看到断开重新算，最多晚 2 分钟提醒【推断】） */
  private volatile Instant gatewayDownSince;

  MonitorService(MonitorRules rules, MonitorCounts counts, MtGatewayClient gateway, RebateHealth rebate, FundsHealth funds, MailHealth mail, EffectiveTime effective,
      Clock clock) {
    this.rules = rules;
    this.counts = counts;
    this.gateway = gateway;
    this.rebate = rebate;
    this.funds = funds;
    this.mail = mail;
    this.effective = effective;
    this.clock = clock;
  }

  /** 一轮：每一项判一次，再删过期的计数 */
  void runOnce() {
    step("网关", () -> checkGateway(gateway.configured(), gateway.configured() && gateway.connected()));
    step("成交同步", this::checkSyncLag);
    step("出金付款", this::checkPayout);
    step("验签失败", this::checkSigFails);
    step("邮件失败", this::checkMail);
    step("限流", this::checkRateLimit);
    step("清计数", () -> counts.purgeBefore(counts.hourNow().minusDays(KEEP_DAYS)));
  }

  private void step(String what, Runnable r) {
    try {
      r.run();
    } catch (RuntimeException e) {
      log.error("运行监控：{}这一项这一轮出错（下一轮再判）：{}", what, e.toString(), e);
    }
  }

  /** 网关和 MT5 断开 &gt; 2 分钟（没配网关不算断开、不提醒） */
  void checkGateway(boolean configured, boolean connected) {
    Instant now = clock.instant();
    if (!configured || connected) {
      gatewayDownSince = null;
      rules.off(T_GATEWAY, "gateway");
      return;
    }
    Instant since = gatewayDownSince;
    if (since == null) gatewayDownSince = since = now;
    Duration down = Duration.between(since, now);
    if (down.compareTo(GATEWAY_DOWN) > 0) {
      rules.on(T_GATEWAY, "gateway", MonitorRules.OPS, new MonitorRules.Text("网关和 MT5 断开超过 2 分钟", "Gateway / MT5 disconnected for over 2 minutes",
          "crm 连不上 mt-gateway 或 MT5，已经 " + minutes(down) + " 分钟（从 " + LocalDateTime.ofInstant(since, java.time.ZoneOffset.UTC).withNano(0) + " UTC 起）。"
              + "门户暂停开户，划转、出金付款查询会失败。请检查 mt-gateway 容器和 MT5 Manager 连接。",
          "crm cannot reach mt-gateway or MT5 for " + minutes(down) + " minutes (since " + LocalDateTime.ofInstant(since, java.time.ZoneOffset.UTC).withNano(0) + " UTC). Account opening is paused and transfers may fail."
              + " Check the mt-gateway container and the MT5 Manager connection."));
    }
  }

  /** 成交同步落后 &gt; 10 分钟：MT5 现在 − 拉取游标（还没拉过不判） */
  void checkSyncLag() {
    Optional<Instant> to = rebate.dealsPulledTo();
    if (to.isEmpty()) {
      rules.off(T_SYNC, "DEAL");
      return;
    }
    Duration lag = Duration.between(to.get(), effective.mt5Now());
    if (lag.compareTo(SYNC_LAG) > 0) {
      rules.on(T_SYNC, "DEAL", MonitorRules.OPS, new MonitorRules.Text("成交同步落后超过 10 分钟", "Deal sync behind by over 10 minutes",
          "成交只拉到 " + to.get() + "（MT5 时钟的 UTC），落后 " + minutes(lag) + " 分钟。算佣、日结会跟着延后。请看拉成交任务的日志（CommissionCalcJob）、网关和时钟提醒。",
          "Deals are pulled only up to " + to.get() + " (MT5-clock UTC), " + minutes(lag) + " minutes behind. Commission and settlement are delayed."
              + " Check the deal pull job logs, the gateway and clock alerts."));
    } else {
      rules.off(T_SYNC, "DEAL");
    }
  }

  /** 出金付款失败 / 状态不明积压：最老一张 &gt; 30 分钟 */
  void checkPayout() {
    FundsHealth.PayoutBacklog b = funds.payoutBacklog();
    LocalDateTime now = ClockConfig.utc(clock);
    if (b.oldestSinceUtc().isPresent()) {
      Duration age = Duration.between(b.oldestSinceUtc().get(), now);
      if (age.compareTo(PAYOUT_OLDEST) > 0) {
        String no = b.oldestTxNo().orElse("—");
        rules.on(T_PAYOUT, "WITHDRAW", MonitorRules.FINANCE, new MonitorRules.Text("出金付款异常积压：最老一张超过 30 分钟", "Payout issues pending: oldest over 30 minutes",
            "有 " + b.count() + " 笔出金付款状态不明或 TopUP 拒绝未确认，最老一张 " + no + " 已等 " + minutes(age) + " 分钟。请到后台资金 › 出金付款待核对处理。",
            b.count() + " withdrawal payout(s) are unclear or rejected-unconfirmed; the oldest, " + no + ", has waited " + minutes(age)
                + " minutes. Handle them under Funds › withdrawal payouts to check."));
        return;
      }
    }
    rules.off(T_PAYOUT, "WITHDRAW");
  }

  /** TopUP 回调验签失败这一小时 ≥ 5 次 */
  void checkSigFails() {
    long n = counts.count(C_SIG, counts.hourNow());
    if (n >= SIG_FAILS) {
      rules.on(T_SIG, "TOPUP", MonitorRules.SIG, new MonitorRules.Text("TopUP 回调验签失败这一小时 " + n + " 次", "TopUP callback signature failures: " + n + " this hour",
          "这一小时（UTC " + counts.hourNow() + " 起）TopUP 回调验签失败 " + n + " 次（阈值 5）。可能是密钥被换了、有人伪造回调。请核对 TopUP 后台的回调密钥和 provider_callback 里验签失败的记录。",
          "TopUP callback signature checks failed " + n + " times this hour (UTC from " + counts.hourNow() + "; threshold 5). The secret may have changed or"
              + " someone may be forging callbacks. Check the callback secret and the failed rows in provider_callback."));
    } else {
      rules.off(T_SIG, "TOPUP");
    }
  }

  /** 邮件连续失败 5 封（同时写超管待办：{@link MailFailTodoSource} 按这条提醒还开着显示） */
  void checkMail() {
    int n = mail.trailingFailures(MAIL_FAILS);
    if (n >= MAIL_FAILS) {
      rules.on(T_MAIL, "SEND", MonitorRules.AMOS_HIGH, new MonitorRules.Text("邮件连续 5 封发送失败", "5 emails in a row failed to send",
          "发件箱最近 5 封信都在重试 2 次后最终失败。验证码、通知、提醒邮件可能都发不出去（这封提醒本身也可能发不出去，后台首页给超管写了待办）。请检查发信服务的配置和额度。",
          "The last 5 emails in the outbox all failed after 2 retries. Codes, notices and alerts may not be going out (this alert may not arrive either;"
              + " a to-do is on the admin home page for super admins). Check the mail service settings and quota."));
    } else {
      rules.off(T_MAIL, "SEND");
    }
  }

  /** 限流 429：这一小时验证码、登录被拦合计 ≥ 200，或同一 IP / 网段 ≥ 50（各算一件事，按 IP / 网段去重） */
  void checkRateLimit() {
    counts.flush(); // 本实例内存里攒的先写进库（别的实例的由它们自己每分钟写）
    LocalDateTime hour = counts.hourNow();
    long total = counts.count(C_RL, hour);
    if (total >= RL_TOTAL) {
      rules.on(T_RL, "ALL", MonitorRules.AMOS_MEDIUM, new MonitorRules.Text("限流：这一小时拦下验证码、登录请求 " + total + " 次",
          "Rate limit: " + total + " code / sign-in requests blocked this hour",
          "这一小时（UTC " + hour + " 起）被限流拦下的验证码、登录请求合计 " + total + " 次（阈值 200）。可能有人在批量试密码或刷验证码；也可能是限流数值太紧（技术方案 11.7）。",
          total + " code / sign-in requests were rate-limited this hour (UTC from " + hour + "; threshold 200). Someone may be guessing passwords or"
              + " flooding codes, or the limits may be too tight."));
    } else {
      rules.off(T_RL, "ALL");
    }
    for (String prefix : new String[] {C_RL_IP, C_RL_NET}) {
      Map<String, Long> hot = counts.atLeast(prefix, hour, RL_PER_SOURCE, 20);
      String kind = prefix.equals(C_RL_IP) ? "IP:" : "NET:";
      // #113 审查 🔴1：这一小时不在热名单里的 IP / 网段，还待处理的提醒自动关（以前只有合计那条会关）
      // 判"还热不热"用不截到 20 个的名单（只是提醒最多发前 20 个），免得第 21 个以后的被误关
      java.util.Set<String> hotObjects = new java.util.HashSet<>();
      for (String k : counts.atLeast(prefix, hour, RL_PER_SOURCE, 500).keySet()) hotObjects.add(kind + k.substring(prefix.length()));
      for (String open : rules.openObjects(T_RL, kind)) if (!hotObjects.contains(open)) rules.off(T_RL, open);
      for (Map.Entry<String, Long> e : hot.entrySet()) {
        String source = e.getKey().substring(prefix.length());
        String object = kind + source;
        rules.on(T_RL, object, MonitorRules.AMOS_MEDIUM, new MonitorRules.Text("限流：" + source + " 这一小时被拦 " + e.getValue() + " 次",
            "Rate limit: " + source + " blocked " + e.getValue() + " times this hour",
            (prefix.equals(C_RL_IP) ? "同一 IP " : "同一网段 ") + source + " 这一小时（UTC " + hour + " 起）的验证码、登录请求被限流拦下 " + e.getValue()
                + " 次（阈值 50）。可能是有人在试密码或刷验证码。",
            "Code / sign-in requests from " + (prefix.equals(C_RL_IP) ? "IP " : "network ") + source + " were rate-limited " + e.getValue()
                + " times this hour (UTC from " + hour + "; threshold 50)."));
      }
    }
  }

  /**
   * 磁盘（{@code crm update} 每分钟报进来，{@code /internal/ops/disk}）：用量 ≥ 70% → 中级发 Amos；低于 → 自动关。返回这次是不是超了阈值。
   */
  boolean disk(String path, int usedPercent) {
    String object = path == null || path.isBlank() ? "/" : path.strip();
    if (usedPercent >= DISK_PERCENT) {
      rules.on(T_DISK, object, MonitorRules.AMOS_MEDIUM, new MonitorRules.Text("磁盘用量 " + usedPercent + "%：" + object, "Disk usage " + usedPercent + "%: " + object,
          "服务器上 " + object + " 所在的磁盘已用 " + usedPercent + "%（阈值 70%）。满了数据库写不进去、日志和备份也会失败。请清理或扩容（技术方案 14.5）。",
          "The disk holding " + object + " on the server is " + usedPercent + "% full (threshold 70%). When full, the database cannot write and logs"
              + " and backups fail. Free up space or add disk."));
      return true;
    }
    rules.off(T_DISK, object);
    return false;
  }

  private static long minutes(Duration d) {
    return d.toMinutes();
  }
}
