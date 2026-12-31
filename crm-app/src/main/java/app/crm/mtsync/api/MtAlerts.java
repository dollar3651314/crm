package app.crm.mtsync.api;

/**
 * 带"同一件事只一条"的 MT5 提醒（第 5 批 B5-5；技术方案 4.9、6.4 第 7 步）。别的模块（算佣）不直接写 {@code mt_alert}，只经这里。
 *
 * <p>同一个 {@code openKey} 还开着（待处理）时只有一条（{@code mt_alert.open_key_u} 唯一键兜底，两个事务同时写也只一条）；
 * 处理 / 确认无需处理之后同一件事再出现会再提醒。每条提醒进后台 MT5 › 提醒、首页待办"MT5 提醒 N 条待处理"。
 *
 * <p>邮件发提醒邮箱"未配返佣的成交"那一类（模板 {@code REBATE_ALERT}）：高级立即发；中级同一类 1 小时内只发一封，
 * 这一小时里后来的提醒由每 5 分钟一轮的汇总任务在满 1 小时后合成一封补发（R-08-05）。
 *
 * <p>在调用方的事务里写（没有事务就自己一句一提交）；撞唯一键只回滚这一句，不连累调用方的事务。
 */
public interface MtAlerts {
  enum Level { HIGH, MEDIUM }

  /** 一条提醒。category 是提醒的种类（最多 16 个字符，例如 NORULE、CALC）；openKey 是这件事的键（最多 160 个字符） */
  record Alert(Level level, String category, String openKey, String titleZh, String titleEn, String bodyZh, String bodyEn) {}

  /** 写一条；同一件事已经有一条待处理的返回 false、什么都不写 */
  boolean raise(Alert alert);

  /**
   * 运行监控的提醒（第 6 批 B6-7，技术方案 13.7、4.9）：和 {@link #raise} 同一张表、同一条"同一 openKey 待处理时只一条"，进后台 MT5 › 提醒和首页待办；
   * 不同的是收件人按 13.7"发给谁"列：提醒邮箱的 categories 这几类，security = true 时再加 {@code SECURITY_ALERT_EMAILS}（Amos、安全类），
   * 地址按小写合并去重后发一封模板 {@code MONITOR_ALERT}；不进 {@link #raise} 那套"未配返佣"汇总信。写成返回 true；已有一条待处理返回 false、不发信。
   *
   * <p>#113 审查 🟡1 🟡2：提醒行总写（同一件事待处理时只一条由 {@code open_key_u} 挡），名额只闸邮件——写成后调 {@code mailQuota}，拿到才发；
   * 写行、拿名额、排发件箱、记 {@code mailed_at} 在同一个事务里，发件箱写不进去整个回滚（名额不会白白用掉）。{@code mailQuota} 为空 = 每次写成都发。
   * 没拿到名额的行 {@code mailed_at} 留空（只记没发）；条件还在、下次再调时（已有待处理的那条）认领它、拿到新名额就补发一封。
   */
  boolean raiseMonitor(Alert alert, java.util.Set<app.crm.alert.api.AlertCategory> categories, boolean security, java.util.function.BooleanSupplier mailQuota);

  /**
   * 按服务器日只提醒一次的任务类提醒（4.9）：{@code dayQuota} 同时闸提醒行和邮件——拿不到（这一天这一类已提醒过，哪怕已确认）就什么都不写；
   * 拿名额、写行、排发件箱、记 {@code mailed_at} 同一个事务（#113 审查 🟡2），发件箱写不进去整个回滚、名额不白用。写成返回 true。
   */
  boolean raiseMonitorOnce(Alert alert, java.util.Set<app.crm.alert.api.AlertCategory> categories, boolean security, java.util.function.BooleanSupplier dayQuota);

  /** 还待处理、openKey 以 prefix 开头的那些 openKey（#113 审查 🔴1：按 IP / 网段的提醒这一小时不热了要能找出来关掉）；最多 limit 个 */
  java.util.List<String> openKeys(String prefix, int limit);

  /**
   * 条件消失后自动关掉（B6-7"恢复就清"）：这个 openKey 还待处理的那一条改成已处理（{@code ack_by} 空 = 系统自动关），返回关了没有。
   * 已被人处理过的、没有的，什么都不做。
   */
  boolean resolve(String openKey);

  /** 这个 openKey 还待处理的那一条是什么时候发现的（UTC）；没有待处理的返回空 */
  java.util.Optional<java.time.LocalDateTime> openSince(String openKey);

  /**
   * crm-proto-gap-2 新 15（验收清单 N3.12）：一直没确认的提醒每天再发一封"已经 N 天没确认"（{@code AlertReminderJob} 每小时一轮调它）。
   * <ul>
   *   <li>只管当初发过信的（{@code mail_route} 不空、{@code mailed_at} 不空）、还待处理的；确认 / 恢复自动关之后不再提醒。</li>
   *   <li>每条从上次发信（第一次是原来那封）起满 24 小时才再提醒，一天最多一次；同一类（category）这一轮到期的合成一封，不按条轰炸。</li>
   *   <li>收件人照当初那封（提醒邮箱的类别按现在的名单取，SEC 加安全提醒邮箱），模板 {@code MONITOR_ALERT}。</li>
   *   <li>几个实例同时跑：先条件更新 {@code reminded_at}（只改到期的），改到几条列几条，改 0 条不发。</li>
   *   <li>一个收件人也没有：认领退回、{@code reminded_at} 不动，记错误日志，下一轮再试。</li>
   *   <li>每天（UTC）最多发 {@code crm.mt.alert-remind-daily-max} 封（默认 20），超了当天不再发、记告警日志，第二天接着发。</li>
   * </ul>
   * 返回这一轮发了几封。
   */
  int remindUnacked();
}
