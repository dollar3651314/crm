package app.crm.mtsync.internal;

import app.crm.alert.api.AlertCategory;
import app.crm.alert.api.AlertRecipients;
import app.crm.common.time.ClockConfig;
import app.crm.mtsync.api.MtAlerts;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * {@link MtAlerts} 的实现（第 5 批 B5-5）：写 {@code mt_alert}（带 open_key），按 R-08-05 发信。
 * <ul>
 *   <li>同一件事只一条：{@code open_key_u}（待处理时 = open_key）唯一键；撞了就是"已经有一条待处理"，返回 false。</li>
 *   <li>高级：同一事务立即排进发件箱，记 {@code mailed_at}。</li>
 *   <li>中级：同一类（category）1 小时内没发过 → 立即发；发过 → 先不发（{@code mailed_at} 空），{@link #mailDigests()} 满 1 小时后把这一类攒下的合成一封。</li>
 * </ul>
 * 收件人是提醒邮箱"未配返佣的成交"那一类（{@link AlertCategory#NORULE}；数据不完整、夏令时推定也发这一类【推断：提醒邮箱 6 类里没有"算佣异常"】）。
 */
@Component
class KeyedAlerts implements MtAlerts {
  private static final Logger log = LoggerFactory.getLogger(KeyedAlerts.class);
  /** 中级提醒同一类多久最多一封 */
  static final long MERGE_MINUTES = 60;
  /** 一封汇总信最多列几条 */
  static final int DIGEST_MAX = 20;

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final AlertRecipients recipients;
  private final TemplateMailer mailer;
  private final TransactionTemplate tx;

  KeyedAlerts(JdbcTemplate jdbc, Clock clock, AlertRecipients recipients, TemplateMailer mailer, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.recipients = recipients;
    this.mailer = mailer;
    this.tx = new TransactionTemplate(txm);
  }

  @Override
  public boolean raise(Alert a) {
    if (a.openKey() == null || a.openKey().isBlank() || a.openKey().length() > 160) throw new IllegalArgumentException("openKey 必填、最多 160 个字符");
    if (a.category() == null || a.category().isBlank() || a.category().length() > 16) throw new IllegalArgumentException("category 必填、最多 16 个字符");
    LocalDateTime now = ClockConfig.utc(clock);
    try {
      // 撞唯一键时 MySQL 只回滚这一句；不经 @Transactional 代理，异常不会把调用方的事务标成只能回滚
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key) VALUES (?,?,?,?,?,?,'OPEN',?,?)",
          a.level().name(), a.category(), cut(a.titleZh(), 200), cut(a.titleEn(), 200), cut(a.bodyZh(), 1000), cut(a.bodyEn(), 1000), now, a.openKey());
    } catch (DuplicateKeyException e) {
      return false;
    }
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    log.warn("提醒（{} / {}）：{}", a.category(), a.openKey(), a.titleZh());
    if (a.level() == Level.MEDIUM) {
      Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND level = 'MEDIUM' AND open_key IS NOT NULL AND mailed_at >= ?", Long.class, a.category(),
          now.minusMinutes(MERGE_MINUTES));
      if (recent != null && recent > 0) return true; // 这一小时发过了：等汇总
    }
    mail(List.of(id), a.level(), a.titleZh(), a.titleEn(), a.bodyZh(), a.bodyEn(), now);
    return true;
  }

  @Override
  public boolean raiseMonitor(Alert a, java.util.Set<AlertCategory> categories, boolean security) {
    if (a.openKey() == null || a.openKey().isBlank() || a.openKey().length() > 160) throw new IllegalArgumentException("openKey 必填、最多 160 个字符");
    if (a.category() == null || a.category().isBlank() || a.category().length() > 16) throw new IllegalArgumentException("category 必填、最多 16 个字符");
    LocalDateTime now = ClockConfig.utc(clock);
    try {
      jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key) VALUES (?,?,?,?,?,?,'OPEN',?,?)",
          a.level().name(), a.category(), cut(a.titleZh(), 200), cut(a.titleEn(), 200), cut(a.bodyZh(), 1000), cut(a.bodyEn(), 1000), now, a.openKey());
    } catch (DuplicateKeyException e) {
      return false;
    }
    long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    log.warn("监控提醒（{} / {}）：{}", a.category(), a.openKey(), a.titleZh());
    List<String> to = new ArrayList<>();
    if (security) to.addAll(mailer.securityAlertEmails());
    if (categories != null) for (AlertCategory c : categories) to.addAll(recipients.emailsOf(c));
    boolean high = a.level() == Level.HIGH;
    int n = mailer.alertList(TemplateKey.MONITOR_ALERT, to, MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal")
        .put("what", a.titleZh(), a.titleEn()).put("detail", a.bodyZh(), a.bodyEn()));
    // 记 mailed_at：一封没发出去（收件人全空）也记，免得"未配返佣"的汇总信把它当成自己那类再发一遍
    jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
    if (n == 0) log.error("监控提醒 {} 没有收件人，邮件没发出去", a.openKey());
    return true;
  }

  @Override
  public boolean resolve(String openKey) {
    if (openKey == null || openKey.isBlank()) return false;
    return jdbc.update("UPDATE mt_alert SET status = 'ACK', ack_by = NULL, ack_at = ? WHERE open_key_u = ?", ClockConfig.utc(clock), openKey) > 0;
  }

  @Override
  public java.util.Optional<LocalDateTime> openSince(String openKey) {
    if (openKey == null || openKey.isBlank()) return java.util.Optional.empty();
    return jdbc.queryForList("SELECT created_at FROM mt_alert WHERE open_key_u = ?", LocalDateTime.class, openKey).stream().findFirst();
  }

  /**
   * 中级提醒的汇总信（{@link RebateAlertMailJob} 每 5 分钟调一次）：每一类还没发信的待处理提醒，这一类 1 小时内没发过信 → 合成一封发出去。
   * 两个实例同时跑：先条件更新 {@code mailed_at}（只改还空着的），改到几条就列几条，改 0 条不发。返回发了几封汇总。
   */
  int mailDigests() {
    LocalDateTime now = ClockConfig.utc(clock);
    int mails = 0;
    for (String category : jdbc.queryForList("SELECT DISTINCT category FROM mt_alert WHERE level = 'MEDIUM' AND open_key IS NOT NULL AND mailed_at IS NULL AND status = 'OPEN'",
        String.class)) {
      Integer sent = tx.execute(s -> digest(category, now));
      mails += sent == null ? 0 : sent;
    }
    return mails;
  }

  private int digest(String category, LocalDateTime now) {
    Long recent = jdbc.queryForObject("SELECT COUNT(*) FROM mt_alert WHERE category = ? AND level = 'MEDIUM' AND open_key IS NOT NULL AND mailed_at >= ?", Long.class, category,
        now.minusMinutes(MERGE_MINUTES));
    if (recent != null && recent > 0) return 0;
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, title_zh, title_en FROM mt_alert WHERE category = ? AND level = 'MEDIUM' AND open_key IS NOT NULL AND mailed_at IS NULL"
        + " AND status = 'OPEN' ORDER BY id LIMIT " + DIGEST_MAX, category);
    List<Long> ids = new ArrayList<>();
    StringBuilder zh = new StringBuilder();
    StringBuilder en = new StringBuilder();
    for (Map<String, Object> r : rows) {
      long id = ((Number) r.get("id")).longValue();
      if (jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ? AND mailed_at IS NULL", now, id) == 0) continue;
      ids.add(id);
      zh.append("· ").append(r.get("title_zh")).append('\n');
      en.append("· ").append(r.get("title_en")).append('\n');
    }
    if (ids.isEmpty()) return 0;
    send(Level.MEDIUM, "这一小时新增 " + ids.size() + " 条提醒", ids.size() + " new alert(s) in the last hour", zh.toString().strip(), en.toString().strip());
    return 1;
  }

  private void mail(List<Long> ids, Level level, String whatZh, String whatEn, String detailZh, String detailEn, LocalDateTime now) {
    if (send(level, whatZh, whatEn, detailZh, detailEn) > 0) {
      for (long id : ids) jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
    }
  }

  private int send(Level level, String whatZh, String whatEn, String detailZh, String detailEn) {
    boolean high = level == Level.HIGH;
    return mailer.alertList(TemplateKey.REBATE_ALERT, recipients.emailsOf(AlertCategory.NORULE),
        MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal").put("what", whatZh, whatEn).put("detail", detailZh, detailEn));
  }

  private static String cut(String s, int max) {
    if (s == null) return "";
    return s.length() <= max ? s : s.substring(0, max - 1) + "…";
  }
}
