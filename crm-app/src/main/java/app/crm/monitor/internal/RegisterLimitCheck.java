package app.crm.monitor.internal;

import app.crm.common.monitor.MonitorCounts;
import app.crm.common.param.SystemParams;
import java.time.LocalDateTime;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 监控项"注册被按来源地址限数挡下"（crm-a-batch#1#9，#304 审查 🟡1）：所有国家都能注册以后，运营商共享地址（东南亚、南亚的手机网络常见）、
 * 公司网络、推介会现场会被算成同一个来源，挡到真客户；以前被挡时运维看不到。
 * <p>{@code PortalRegisterIpLimit} 每拒一次按地址记一次 {@link MonitorCounts#REG_IP}；这里每分钟看这一小时被拒过的地址，<b>每个地址每小时一条</b>中级提醒
 * （发 SECURITY_ALERT_EMAILS，同限流 429 那一组；进后台提醒列表），对象是"地址@整点"：同一小时同一地址只一条、一封（{@link MonitorRules#on} 的唯一键 + 名额），
 * 下一个小时还被挡就再来一条；前面几个小时的自动关（列表不越堆越多）。正文写地址段、这一小时到发现时挡了几次、现在的上限和去哪改。
 * 每一轮最多列 {@link #LIST_MAX} 个地址（大量地址都被挡说明是成批注册，看前几个就够）。和别的监控项一样由 {@link MonitorJob} 每分钟调一次。
 * <p><b>邮件名额</b>（crm-a-batch#1#11，#304 复审 🟡1：原来每个地址每小时一封，探针 40 个地址 2 分钟发了 39 封，理论上一小时约 1200 封；
 * 被每天上限挡一整天的共享地址一天 24 封）：
 * <ul>
 *   <li>这一类<b>每小时总共最多 {@link #MAIL_PER_HOUR} 封</b>（20：一个人一小时还看得过来；真有 20 个以上地址同时被挡多半是成批注册，单独的信再多也不会多处理什么）；
 *       名额用完后被挡的地址不单独发信，只进后台列表，另记一条"这一小时另外还有 N 个地址被挡"的汇总提醒（每小时一封）；</li>
 *   <li><b>同一个地址每个 UTC 日只在第一次单独发信</b>，之后几个小时还被挡只更新后台列表（每小时一行），不再发信。</li>
 * </ul>
 * 所以这一类一小时最多 21 封（20 封单独的 + 1 封汇总）。名额都在 monitor_count 里按唯一键拿（{@link MonitorCounts#once}），多个实例同时判也不会多发。
 */
@Component
class RegisterLimitCheck {
  private static final Logger log = LoggerFactory.getLogger(RegisterLimitCheck.class);
  static final String T_REG = "MON_REG_IP";
  static final int LIST_MAX = 20;
  /** 这一类每小时最多单独发几封信（理由见类注释） */
  static final int MAIL_PER_HOUR = 20;
  /** 汇总提醒的对象前缀（"MORE@整点"） */
  static final String MORE = "MORE";

  private final MonitorRules rules;
  private final MonitorCounts counts;
  private final SystemParams params;

  RegisterLimitCheck(MonitorRules rules, MonitorCounts counts, SystemParams params) {
    this.rules = rules;
    this.counts = counts;
    this.params = params;
  }

  void runOnce() {
    try {
      check();
    } catch (RuntimeException e) {
      log.error("运行监控：注册限数这一项这一轮出错（下一轮再判）：{}", e.toString(), e);
    }
  }

  void check() {
    counts.flush(); // 本实例内存里攒的先写进库（别的实例的由它们自己每分钟写）
    LocalDateTime hour = counts.hourNow();
    String at = "@" + hour;
    for (String open : rules.openObjects(T_REG, "")) if (!open.endsWith(at)) rules.off(T_REG, open);
    Map<String, Long> hit = counts.atLeast(MonitorCounts.REG_IP, hour, 1, LIST_MAX);
    if (hit.isEmpty()) return;
    int perHour = params.registerIpPerHour();
    int perDay = params.registerIpPerDay();
    for (Map.Entry<String, Long> e : hit.entrySet()) {
      String source = e.getKey().substring(MonitorCounts.REG_IP.length());
      long n = e.getValue();
      String object = source + at;
      rules.on(T_REG, object, MonitorRules.AMOS_MEDIUM, new MonitorRules.Text(
          "注册被限：" + source + " 这一小时已挡 " + n + " 次",
          "Sign-up limit: " + source + " blocked " + n + " times this hour",
          "来源地址 " + source + "（IPv4 按单个地址、IPv6 按 /64）这一小时（UTC " + hour + " 起）注册成功数到了上限，到发现时已挡下 " + n
              + " 次注册 / 发注册验证码（门户提示\"这个网络注册的账号太多了\"）。现在的上限：每小时 " + perHour + " 个、每天 " + perDay + " 个。"
              + "如果是推介会、公司网络或手机运营商的共享地址（真客户），超管可在后台\"设置 › 系统参数\"调高，保存后马上生效；如果是成批注册，保持不动。",
          "Source " + source + " (single IPv4 address or IPv6 /64) reached the sign-up limit this hour (UTC from " + hour + "); " + n
              + " sign-up / sign-up code requests were blocked so far. Current limits: " + perHour + " per hour, " + perDay + " per day. If these are real"
              + " customers behind a shared address (event, office, mobile carrier), a super admin can raise the limits in Settings › System parameters;"
              + " it takes effect immediately."), () -> mailGate(source, object));
    }
    // 名额用完或地址多到一轮列不下时：每小时一条汇总（同一小时只一条、一封；数字是第一次发现时的）。
    // "另外"= 这一小时被挡的地址总数 − 这一小时单独发了信的（含今天早些时候已发过、这一小时只进列表的）
    int total = counts.atLeast(MonitorCounts.REG_IP, hour, 1, 100_000).size();
    int mailed = counts.atLeast(MonitorCounts.GATE + T_REG + ":MAIL:", hour, 1, MAIL_PER_HOUR + 1).size();
    int more = total - mailed;
    if (more > 0 && (mailed >= MAIL_PER_HOUR || total > LIST_MAX)) {
      rules.on(T_REG, MORE + at, MonitorRules.AMOS_MEDIUM, new MonitorRules.Text(
          "注册被限：这一小时另外还有 " + more + " 个地址被挡",
          "Sign-up limit: " + more + " more addresses blocked this hour",
          "这一小时（UTC " + hour + " 起）被注册限数挡下的地址太多（到发现时共 " + total + " 个），单独的提醒信这一小时发了 " + mailed + " 封（每小时最多 "
              + MAIL_PER_HOUR + " 封）；另外 " + more + " 个地址这一小时没单独发信（后台提醒列表每轮列被挡最多的 " + LIST_MAX + " 个）。这么多地址同时被挡多半是成批注册；如果是大型活动的真客户，超管可在后台\"设置 › 系统参数\"调高上限。",
          "Too many addresses hit the sign-up limit this hour (UTC from " + hour + "; " + total + " so far); " + mailed + " individual alert emails were sent (at most "
              + MAIL_PER_HOUR + " per hour) and " + more + " more addresses got no individual email this hour. This usually means bulk sign-ups."));
    }
  }

  /**
   * 这个地址这次要不要单独发信（在写提醒行的同一事务里调）：① 这个地址这一小时的名额（同一件事只一次）；② 今天已经单独发过 → 不发；
   * ③ 这一小时的总名额还有 → 拿一个、记"今天发过"，发；没有了 → 不发（算进汇总的"另外还有"）。
   */
  private boolean mailGate(String source, String object) {
    if (!counts.once(T_REG + ":" + object)) return false;
    LocalDateTime day = counts.hourNow().toLocalDate().atStartOfDay();
    if (counts.count(MonitorCounts.GATE + firstKey(source), day) > 0) return false;
    for (int i = 0; i < MAIL_PER_HOUR; i++) {
      if (counts.once(T_REG + ":MAIL:" + i)) {
        counts.once(firstKey(source), day);
        return true;
      }
    }
    return false;
  }

  private static String firstKey(String source) {
    return T_REG + ":DAY:" + source;
  }

}
