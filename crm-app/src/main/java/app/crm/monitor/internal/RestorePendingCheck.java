package app.crm.monitor.internal;

import app.crm.restore.api.RestoreGate;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 监控项"恢复数据待确认"（第 6 批任务书 -6 Q8 留下、第 7 批 Q8 默认 A 放进 B7-1）：{@code restore.pending} 为真时<b>每个 UTC 小时一条</b>高级提醒，
 * 发 {@code SECURITY_ALERT_EMAILS}（同第 6 批 Q9 的"Amos"）。按小时去重：对象是"PENDING:小时"，同一小时只一行一封（{@link MonitorRules#on} 的唯一键 + 名额）；
 * 下一个小时还为真就再来一条，免得一条提醒被处理掉后没人记得还停着。确认后（pending 为假）把还开着的这类提醒全部自动关。
 * 和 {@link MonitorService} 的各项一样由 {@link MonitorJob} 每分钟调一次。
 */
@Component
class RestorePendingCheck {
  private static final Logger log = LoggerFactory.getLogger(RestorePendingCheck.class);
  static final String T_RESTORE = "MON_RESTORE";
  static final String OBJECT_PREFIX = "PENDING:";

  private final MonitorRules rules;
  private final RestoreGate gate;
  private final app.crm.common.monitor.MonitorCounts counts;

  RestorePendingCheck(MonitorRules rules, RestoreGate gate, app.crm.common.monitor.MonitorCounts counts) {
    this.rules = rules;
    this.gate = gate;
    this.counts = counts;
  }

  void runOnce() {
    try {
      check();
    } catch (RuntimeException e) {
      log.error("运行监控：恢复数据这一项这一轮出错（下一轮再判）：{}", e.toString(), e);
    }
  }

  void check() {
    var s = gate.state().filter(RestoreGate.State::pending);
    if (s.isEmpty()) {
      for (String open : rules.openObjects(T_RESTORE, OBJECT_PREFIX)) rules.off(T_RESTORE, open);
      return;
    }
    LocalDateTime hour = counts.hourNow();
    // 前面几个小时还开着的先关（每小时只留当前这一条，后台提醒列表不越堆越多）
    String current = OBJECT_PREFIX + hour;
    for (String open : rules.openObjects(T_RESTORE, OBJECT_PREFIX)) if (!open.equals(current)) rules.off(T_RESTORE, open);
    LocalDateTime at = s.get().restoredAtUtc();
    LocalDateTime point = s.get().restorePointUtc();
    rules.on(T_RESTORE, current, MonitorRules.AMOS_HIGH, new MonitorRules.Text("恢复数据待确认：出金、调账、划转都停着", "Data restore pending: payouts, adjustments and transfers are on hold",
        "crm 在 " + at + " UTC 恢复了数据（恢复点 " + point + " UTC），现在出金不发、调账和划转停在待发、5 个业务开关全关。"
            + "财务逐笔核对完后由负责人在服务器上执行 crm restore-confirm；确认前每小时提醒一次。",
        "crm restored data at " + at + " UTC (restore point " + point + " UTC). Payouts are not sent, adjustments and transfers are on hold and all 5 business switches"
            + " are off. After finance checks each item, the administrator in charge runs crm restore-confirm on the server; this reminder repeats hourly until then."));
  }
}
