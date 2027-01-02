package app.crm.mtsync.internal;

import app.crm.alert.api.AlertCategory;
import app.crm.alert.api.AlertRecipients;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.ClockHealth;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 时钟告警（B147；技术方案 10.5 末段，N4 默认）：每分钟取样之后（{@link ClockSampleJob#run}，取样失败也照样判）按 {@link ClockHealth} 写 MT5 提醒
 * （{@code mt_alert}，后台 MT5 › 提醒、首页待办"MT5 提醒 N 条待处理"）：
 * <ul>
 *   <li>超过 10 分钟没新样本 → 提醒（黄，{@link #STALE}）；</li>
 *   <li>偏差绝对值 &gt; 60 秒 → 高级提醒（红，{@link #SKEW}），算佣暂停；</li>
 *   <li>相邻两条样本变化 &gt; 30 秒 → 高级提醒（红，{@link #JUMP}），算佣暂停。</li>
 * </ul>
 * 不刷屏：同一类还有没处理的提醒，或 {@link #REPEAT_MINUTES} 分钟内发过，就不再发。暂停算佣本身不存状态，B5-2 每轮调 {@link ClockHealth#check()}。
 * <p>crm-ops#2：① 条件消失就自动关（同 B6-7"恢复就清"）：样本恢复 → 关"取样中断"，偏差回到 60 秒内 → 关"偏差超过 60 秒"，相邻两次一致 → 关"突变"；
 * 关的是还待处理的那条（{@code status} 改 ACK、{@code ack_by} 空 = 系统自动关），不改正文。原来一直不关，测试服 01-01 14:08 那条"最近一条样本 13:50:55"
 * 在样本早已恢复后还挂着，被当成"取样一直中断"。② "取样中断"的正文按当时算佣实际停没停写：样本旧了本身不停算佣，但最后两条样本偏差太大或跳变时
 * 算佣是停着的（要等新样本），原来一律写"算佣不暂停"。
 * <p>邮件（说明书 32 的 E-40"时钟偏差异常、暂停算佣 → 提醒邮箱：高级，立即发"）：每写一条提醒，同一事务里立即给提醒邮箱"MT5 异常"那一类发一封
 * （模板 {@code CLOCK_ALERT}，{@link TemplateMailer#alertList}），记 {@code mt_alert.mailed_at}；不重发的规则和站内提醒同一条（没写提醒就不发信）。
 * 红的两种标"高级"；旧标"普通"【推断：E-40 只写了"时钟偏差异常"，10.5 对旧只说"发提醒"、对另两种说"发高级提醒"】，也立即发——
 * 同一类 60 分钟内最多一条，等于 TZ-6"普通提醒同一类 1 小时内合并成一封"。发到"MT5 异常"那一类是【推断】（提醒邮箱 6 类里没有"时钟"）。
 */
@Component
class ClockAlerts {
  private static final Logger log = LoggerFactory.getLogger(ClockAlerts.class);
  static final String STALE = "CLOCK_STALE";
  static final String SKEW = "CLOCK_SKEW";
  static final String JUMP = "CLOCK_JUMP";
  /** 同一类提醒被人处理掉之后，多久内不再发（从那条的创建时刻算） */
  static final long REPEAT_MINUTES = 60;
  /**
   * 系统自动关的（条件消失，{@link #resolve}）不算进上面的 60 分钟，改按自动关的时刻防抖这么久（crm-ops#2，#361 审查 🟡1：原来自动关后 60 分钟内再出同样的问题不报）。
   * 取 10 分钟：等于"取样中断"的判定时长 {@link ClockHealth#STALE_AFTER}——自动关说明刚取到样本，再次"10 分钟没样本"最早也在 10 分钟后，所以二次中断一分钟都不会被压；
   * 偏差 / 突变在两个值之间来回跳时，同一类最多约 10 分钟一条（一封信），不刷屏，而条件一直在的话最多晚 10 分钟报出来。
   */
  static final long FLAP_MINUTES = 10;
  /** 系统自动关的那条：{@link #resolve} 写的（人处理的 ack_by 是员工号） */
  private static final String AUTO_CLOSED = "(status = 'ACK' AND ack_by IS NULL AND ack_at IS NOT NULL)";

  private final ClockHealth health;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final AlertRecipients recipients;
  private final TemplateMailer mailer;

  ClockAlerts(ClockHealth health, JdbcTemplate jdbc, Clock clock, AlertRecipients recipients, TemplateMailer mailer) {
    this.health = health;
    this.jdbc = jdbc;
    this.clock = clock;
    this.recipients = recipients;
    this.mailer = mailer;
  }

  /** 判一次、该发的发；返回这次判断的结果 */
  @Transactional
  public ClockHealth.Status check() {
    ClockHealth.Status s = health.check();
    if (s.stale()) {
      String since = s.latestAtUtc() == null ? "一条样本都没有" : "最近一条样本取于 " + s.latestAtUtc() + "（UTC）";
      String sinceEn = s.latestAtUtc() == null ? "no sample yet" : "last at " + s.latestAtUtc() + " UTC";
      String calcZh = s.calcPaused() ? "算佣现在是暂停的：最后两条样本" + pauseWhyZh(s) + "，要取到新样本、且偏差在 60 秒内、连续两次一致才自动接着算"
          : "算佣不暂停";
      String calcEn = s.calcPaused() ? "commission calculation is paused: the last two samples " + pauseWhyEn(s)
          + "; it resumes once new samples are within 60 s and two in a row agree" : "commission calculation continues";
      raise("MEDIUM", STALE, "MT5 时钟取样中断", "MT5 clock sampling stopped",
          "超过 10 分钟没取到 MT5 时钟样本（" + since + "）。生效时刻照常用最后一次测得的偏差，" + calcZh + "；请检查网关和 MT5 连接。取到新样本后这条提醒自动关闭。",
          "No MT5 clock sample for over 10 minutes (" + sinceEn + "). Effective times keep using the last skew; " + calcEn
              + ". Check the gateway and MT5 connection. This alert closes itself once a new sample arrives.");
    } else {
      resolve(STALE);
    }
    if (s.skewTooLarge()) {
      raise("HIGH", SKEW, "MT5 时钟偏差超过 60 秒，算佣已暂停", "MT5 clock skew over 60 s, commission paused",
          "MT5 时钟和 crm 时钟相差 " + s.skewMs() + " 毫秒（超过 60 秒）。算佣已暂停（审批不暂停），偏差回到 60 秒内且连续两次样本一致后自动从游标接着算。",
          "MT5 clock differs from crm by " + s.skewMs() + " ms (over 60 s). Commission calculation is paused (approvals are not); it resumes from the cursor once two consecutive samples agree within 60 s.");
    } else {
      resolve(SKEW);
    }
    if (s.jumped()) {
      raise("HIGH", JUMP, "MT5 时钟偏差突变超过 30 秒，算佣已暂停", "MT5 clock skew jumped over 30 s, commission paused",
          "相邻两次时钟样本的偏差变化了 " + s.jumpMs() + " 毫秒（超过 30 秒）。算佣已暂停（审批不暂停），连续两次样本一致后自动从游标接着算。",
          "Clock skew changed by " + s.jumpMs() + " ms between two consecutive samples (over 30 s). Commission calculation is paused (approvals are not); it resumes from the cursor once two consecutive samples agree.");
    } else {
      resolve(JUMP);
    }
    return s;
  }

  private static String pauseWhyZh(ClockHealth.Status s) {
    if (s.skewTooLarge()) return "偏差 " + s.skewMs() + " 毫秒（超过 60 秒）";
    return "相差 " + s.jumpMs() + " 毫秒（超过 30 秒）";
  }

  private static String pauseWhyEn(ClockHealth.Status s) {
    if (s.skewTooLarge()) return "show a skew of " + s.skewMs() + " ms (over 60 s)";
    return "differ by " + s.jumpMs() + " ms (over 30 s)";
  }

  /** 条件已经消失：这一类还待处理的那条改成已处理（ack_by 空 = 系统自动关）；关了返回 true */
  boolean resolve(String category) {
    // 先普通读出待处理的 id，再按主键逐条改（带 status = 'OPEN'，期间被人处理掉的改 0 行）：不按非唯一列加锁（check-lock-index，#223）
    int n = 0;
    for (Long id : jdbc.queryForList("SELECT id FROM mt_alert WHERE category = ? AND status = 'OPEN'", Long.class, category)) {
      n += jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = NULL, ack_at = ? WHERE id = ? AND status = 'OPEN'", ClockConfig.utc(clock), id);
    }
    if (n > 0) log.info("时钟告警（{}）条件已消失，自动关闭 {} 条", category, n);
    return n > 0;
  }

  /**
   * 不发的情况：同类有没处理的；被人处理过的那条创建在 REPEAT_MINUTES 内；系统自动关（ACK、ack_by 空、ack_at 非空）的那条在 FLAP_MINUTES 内自动关。发了返回 true
   */
  boolean raise(String level, String category, String titleZh, String titleEn, String bodyZh, String bodyEn) {
    LocalDateTime now = ClockConfig.utc(clock);
    Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND (status = 'OPEN'"
        + " OR (" + AUTO_CLOSED + " AND ack_at >= ?)"
        + " OR (NOT " + AUTO_CLOSED + " AND created_at >= ?))", Long.class, category, now.minusMinutes(FLAP_MINUTES), now.minusMinutes(REPEAT_MINUTES));
    if (recent != null && recent > 0) return false;
    // crm-proto-gap-2 新 15：记下发给"MT5 异常"那一类，没确认时每天再提醒（KeyedAlerts.remindUnacked）
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, mail_route) VALUES (?,?,?,?,?,?,?,?,?)", level, category,
        titleZh, titleEn, bodyZh, bodyEn, "OPEN", now, AlertCategory.MT5.name());
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    log.warn("时钟告警（{}）：{}", category, bodyZh);
    boolean high = "HIGH".equals(level);
    int sent = mailer.alertList(TemplateKey.CLOCK_ALERT, recipients.emailsOf(AlertCategory.MT5),
        MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal").put("what", titleZh, titleEn).put("detail", bodyZh, bodyEn));
    if (sent > 0) jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
    return true;
  }
}
