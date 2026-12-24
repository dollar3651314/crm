package app.crm.monitor.api;

import java.time.LocalDate;

/**
 * 运行监控给别的模块的入口（第 6 批 B6-7，技术方案 13.7、7.2、7.5）。每分钟一轮的监控任务在模块内部，不经这里。
 * <ul>
 *   <li>{@link #disk}：{@code crm update} 每分钟查磁盘后经 {@code /internal/ops/disk} 报进来。</li>
 *   <li>{@link #heartbeat}、{@link #nightlyChecks}：夜间任务链（B6-1 的 {@code NightlyChainService}）第 ④ 步完成时、第 ⑤ 步调（#113 跟进接上）。</li>
 * </ul>
 */
public interface Monitor {
  /** 磁盘用量（百分比，0～100）：≥ 70% 中级提醒发 Amos（Q9：SECURITY_ALERT_EMAILS），低于就自动关。返回这次是不是超了阈值 */
  boolean disk(String path, int usedPercent);

  /** 外部心跳这一次的结果 */
  enum Heartbeat { SENT, NOT_CONFIGURED, FAILED }

  /**
   * 外部心跳（7.2"01:00 前做完"那一行、N14）：夜间任务链第 ④ 步完成时调一次，对 {@code CRM_HEARTBEAT_URL} 发一次 GET（超时 10 秒）。
   * 变量为空 → 不发（{@code crm update} 提醒"心跳没配"）；发不出去 / 回的不是 2xx → 只记日志 + 一条高级提醒（运营 + Amos，同一服务器日一条），
   * <b>不抛异常、不挡链</b>。
   */
  Heartbeat heartbeat(LocalDate serverDay);

  /** 链第 ⑤ 步的结果：核了几个钱包、几处对不上；重算对比核了几条明细、几条对不上、几条数据不全算不出 */
  record Checks(int wallets, int walletMismatches, int recheckChecked, int recheckMismatches, int recheckIncomplete) {}

  /**
   * 夜间任务链第 ⑤ 步（7.2 第 5 行，不算进 01:00）：重算对比（D 日佣金明细按 6.4 重算一遍，只比不改）+ 钱包核对（7.5 三项）。
   * 不一致 → 高级提醒发安全类收件人（4.9：重算对比不一致、钱包核对不一致是安全类），同一服务器日每类只一条（重跑不重复发）；<b>不自动改任何数据</b>。
   */
  Checks nightlyChecks(LocalDate serverDay);

  /**
   * 宿主机 {@code crm} 命令报来的服务器事件（第 8 批 B8-1；R9"{@code crm update} 告警只写系统日志，生产没人看日志就等于没告警"）：
   * 高级提醒发 Amos（{@code SECURITY_ALERT_EMAILS}），同时进后台待办。{@code kind} 是类别（health、config、busy、memory、web、operators-temp、server-cmd），
   * {@code object} 区分同一类里的不同件事：部署告警传 UTC 小时（同一类每小时一条、一封），服务器命令传发生时刻（每次一条）。
   * {@code detail} 只有宿主机写的说明（不含任何密钥），按字截到 500。同一件事已有待处理的一条时不再写、不再发，返回 false。
   */
  boolean serverAlert(String kind, String object, String titleZh, String detail);
}
