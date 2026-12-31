package app.crm.monitor.internal;

import app.crm.alert.api.AlertCategory;
import app.crm.common.monitor.MonitorCounts;
import app.crm.mtsync.api.MtAlerts;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 监控提醒的"开 / 关"（第 6 批 B6-7）：每条监控项每轮判一次，条件成立 → {@link #on}，不成立 → {@link #off}。
 * <ul>
 *   <li>去重两层：同一件事（类型 + 对象）还待处理时 {@code mt_alert.open_key_u} 唯一键只留一条（行总写）；同一件事每个 UTC 小时只有一次"邮件名额"
 *       （{@link MonitorCounts#once}，唯一键 (kind, hour_utc)），两个实例同时判只一个拿到；名额只闸邮件（#113 审查 🟡1）。都不先 COUNT 再 INSERT（问题索引 B178）。</li>
 *   <li>恢复就清：条件不成立时把还待处理的那条自动关掉（{@link MtAlerts#resolve}）；被人处理掉、条件还在 → 下一个小时再提醒一次。</li>
 * </ul>
 */
@Component
class MonitorRules {
  private static final Logger log = LoggerFactory.getLogger(MonitorRules.class);

  /** 一条监控提醒怎么发：级别、提醒邮箱哪几类、要不要加 SECURITY_ALERT_EMAILS（13.7"发给谁"列，Q9 默认） */
  record Route(MtAlerts.Level level, Set<AlertCategory> categories, boolean security) {}

  /** 运营提醒邮箱 + 后台待办（网关断开、成交同步落后；Q9：运营 = 提醒邮箱"MT5 异常"类） */
  static final Route OPS = new Route(MtAlerts.Level.HIGH, Set.of(AlertCategory.MT5), false);
  /** 财务提醒邮箱（出金付款积压；Q9：财务 = 提醒邮箱"出金付款异常"类） */
  static final Route FINANCE = new Route(MtAlerts.Level.HIGH, Set.of(AlertCategory.PAYOUT), false);
  /** 安全类收件人（验签失败；提醒邮箱另有"TopUP 回调验签失败"一类，一起发【推断】） */
  static final Route SIG = new Route(MtAlerts.Level.HIGH, Set.of(AlertCategory.SIG), true);
  /** 发给 Amos，高级（邮件连续失败；Q9：Amos = SECURITY_ALERT_EMAILS） */
  static final Route AMOS_HIGH = new Route(MtAlerts.Level.HIGH, Set.of(), true);
  /** 发给 Amos，中级（磁盘；限流 429 是"Amos + 安全类"，也是这一组地址） */
  static final Route AMOS_MEDIUM = new Route(MtAlerts.Level.MEDIUM, Set.of(), true);
  /** 运营 + Amos，高级（外部心跳发不出去，同 13.7"夜间任务链没做完"那一行） */
  static final Route OPS_AMOS = new Route(MtAlerts.Level.HIGH, Set.of(AlertCategory.MT5), true);

  /** 一条提醒的文字 */
  record Text(String titleZh, String titleEn, String bodyZh, String bodyEn) {}

  private final MtAlerts alerts;
  private final MonitorCounts counts;

  MonitorRules(MtAlerts alerts, MonitorCounts counts) {
    this.alerts = alerts;
    this.counts = counts;
  }

  static String openKey(String type, String object) {
    return "MON:" + type + ":" + object;
  }

  /**
   * 条件成立：提醒行总写（同一件事待处理时只一条，由 open_key_u 挡）；这一小时的名额只闸邮件，写行、拿名额、发信同一事务（#113 审查 🟡1 🟡2）。
   * 写成（之前没有待处理的）返回 true。
   */
  boolean on(String type, String object, Route route, Text text) {
    return on(type, object, route, text, () -> counts.once(type + ":" + object));
  }

  /**
   * 同上，邮件名额由调用方给（crm-a-batch#1#11：按对象发的提醒另有"这一类每小时总名额""同一对象每天只发一次"）。mailGate 在写行的同一事务里调；
   * 补发那条路（已有待处理行、当初没发信）拿不到名额会整个回滚，mailGate 里拿的名额一起撤回。
   */
  boolean on(String type, String object, Route route, Text text, java.util.function.BooleanSupplier mailGate) {
    boolean raised = alerts.raiseMonitor(new MtAlerts.Alert(route.level(), type, openKey(type, object), text.titleZh(), text.titleEn(), text.bodyZh(), text.bodyEn()),
        route.categories(), route.security(), mailGate);
    if (raised) log.warn("监控：{} / {} 触发", type, object);
    return raised;
  }

  /** 还待处理的、这一类里对象以 objectPrefix 开头的对象（#113 审查 🔴1：按 IP / 网段的提醒要按"这一小时还热不热"逐个关） */
  java.util.List<String> openObjects(String type, String objectPrefix) {
    String p = openKey(type, objectPrefix);
    String head = openKey(type, "");
    return alerts.openKeys(p, 500).stream().map(k -> k.substring(head.length())).toList();
  }

  /** 条件不成立：还待处理的那条自动关掉 */
  boolean off(String type, String object) {
    boolean closed = alerts.resolve(openKey(type, object));
    if (closed) log.info("监控：{} / {} 已恢复，提醒自动关闭", type, object);
    return closed;
  }
}
