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
}
