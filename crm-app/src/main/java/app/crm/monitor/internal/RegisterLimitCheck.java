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
 * 一小时最多列 {@link #LIST_MAX} 个地址（大量地址都被挡说明是成批注册，看前几个就够）。和别的监控项一样由 {@link MonitorJob} 每分钟调一次。
 */
@Component
class RegisterLimitCheck {
  private static final Logger log = LoggerFactory.getLogger(RegisterLimitCheck.class);
  static final String T_REG = "MON_REG_IP";
  static final int LIST_MAX = 20;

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
      rules.on(T_REG, source + at, MonitorRules.AMOS_MEDIUM, new MonitorRules.Text(
          "注册被限：" + source + " 这一小时已挡 " + n + " 次",
          "Sign-up limit: " + source + " blocked " + n + " times this hour",
          "来源地址 " + source + "（IPv4 按单个地址、IPv6 按 /64）这一小时（UTC " + hour + " 起）注册成功数到了上限，到发现时已挡下 " + n
              + " 次注册 / 发注册验证码（门户提示\"这个网络注册的账号太多了\"）。现在的上限：每小时 " + perHour + " 个、每天 " + perDay + " 个。"
              + "如果是推介会、公司网络或手机运营商的共享地址（真客户），超管可在后台\"设置 › 系统参数\"调高，保存后马上生效；如果是成批注册，保持不动。",
          "Source " + source + " (single IPv4 address or IPv6 /64) reached the sign-up limit this hour (UTC from " + hour + "); " + n
              + " sign-up / sign-up code requests were blocked so far. Current limits: " + perHour + " per hour, " + perDay + " per day. If these are real"
              + " customers behind a shared address (event, office, mobile carrier), a super admin can raise the limits in Settings › System parameters;"
              + " it takes effect immediately."));
    }
  }
}
