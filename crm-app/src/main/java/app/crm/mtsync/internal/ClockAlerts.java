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
  /** 同一类提醒处理掉之后，多久内不再发 */
  static final long REPEAT_MINUTES = 60;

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
      raise("MEDIUM", STALE, "MT5 时钟取样中断", "MT5 clock sampling stopped",
          "超过 10 分钟没取到 MT5 时钟样本（" + since + "）。生效时刻照常用最后一次测得的偏差，算佣不暂停；请检查网关和 MT5 连接。",
          "No MT5 clock sample for over 10 minutes (" + (s.latestAtUtc() == null ? "no sample yet" : "last at " + s.latestAtUtc() + " UTC")
              + "). Effective times keep using the last skew; commission calculation continues. Check the gateway and MT5 connection.");
    }
    if (s.skewTooLarge()) {
      raise("HIGH", SKEW, "MT5 时钟偏差超过 60 秒，算佣已暂停", "MT5 clock skew over 60 s, commission paused",
          "MT5 时钟和 crm 时钟相差 " + s.skewMs() + " 毫秒（超过 60 秒）。算佣已暂停（审批不暂停），偏差回到 60 秒内且连续两次样本一致后自动从游标接着算。",
          "MT5 clock differs from crm by " + s.skewMs() + " ms (over 60 s). Commission calculation is paused (approvals are not); it resumes from the cursor once two consecutive samples agree within 60 s.");
    }
    if (s.jumped()) {
      raise("HIGH", JUMP, "MT5 时钟偏差突变超过 30 秒，算佣已暂停", "MT5 clock skew jumped over 30 s, commission paused",
          "相邻两次时钟样本的偏差变化了 " + s.jumpMs() + " 毫秒（超过 30 秒）。算佣已暂停（审批不暂停），连续两次样本一致后自动从游标接着算。",
          "Clock skew changed by " + s.jumpMs() + " ms between two consecutive samples (over 30 s). Commission calculation is paused (approvals are not); it resumes from the cursor once two consecutive samples agree.");
    }
    return s;
  }

  /** 同类有没处理的、或 REPEAT_MINUTES 内发过的就不发；发了返回 true */
  boolean raise(String level, String category, String titleZh, String titleEn, String bodyZh, String bodyEn) {
    LocalDateTime now = ClockConfig.utc(clock);
    Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND (status = 'OPEN' OR created_at >= ?)", Long.class, category,
        now.minusMinutes(REPEAT_MINUTES));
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
