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
    // 撞唯一键时 MySQL 只回滚这一句；不经 @Transactional 代理，异常不会把调用方的事务标成只能回滚
    Long id = insert(a, now);
    if (id == null) return false;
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
  public boolean raiseMonitor(Alert a, java.util.Set<AlertCategory> categories, boolean security, java.util.function.BooleanSupplier mailQuota) {
    if (a.openKey() == null || a.openKey().isBlank() || a.openKey().length() > 160) throw new IllegalArgumentException("openKey 必填、最多 160 个字符");
    if (a.category() == null || a.category().isBlank() || a.category().length() > 16) throw new IllegalArgumentException("category 必填、最多 16 个字符");
    LocalDateTime now = ClockConfig.utc(clock);
    // #113 审查 🟡2：写行 → 拿名额 → 排发件箱 → 记 mailed_at 同一个事务；发件箱写不进去整个回滚，名额不白用（第一句是插入，没有先读）
    Boolean raised = tx.execute(s -> {
      Long id = insert(a, now);
      if (id == null) return null;
      log.warn("监控提醒（{} / {}）：{}", a.category(), a.openKey(), a.titleZh());
      // #113 审查 🟡1：名额只闸邮件，行照写（同一件事待处理时只一条由 open_key_u 挡）
      if (mailQuota == null || mailQuota.getAsBoolean()) {
        mail(a, categories, security);
        // 记 mailed_at：收件人全空没发出去也记（这一次算发过）
        jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
      } else {
        // 名额没拿到（这一小时这件事已发过信）：只记不发，mailed_at 留空，条件还在的话下一个小时补发；"未配返佣"汇总信不收 MON: 开头的
        log.info("监控提醒 {}：这一小时已经发过信，这条先只记", a.openKey());
      }
      return true;
    });
    if (raised == null && mailQuota != null) {
      // 已有一条待处理的：它当初没拿到名额（mailed_at 空，只记没发）→ 另起一个事务先认领（条件更新，第一句），再拿这一小时的名额，拿到就补发；拿不到撤回认领。
      // 不放在上面插入失败的那个事务里：插重了的那句已拿着这行唯一索引的共享锁，多个实例同时再去更新同一行会互相等成死锁（MonitorDbTest 8 线程那条测出来的）
      tx.executeWithoutResult(s -> {
        if (jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE open_key_u = ? AND mailed_at IS NULL", now, a.openKey()) != 1) return;
        if (mailQuota.getAsBoolean()) {
          mail(a, categories, security);
        } else {
          s.setRollbackOnly();
        }
      });
    }
    return Boolean.TRUE.equals(raised);
  }

  @Override
  public boolean raiseMonitorOnce(Alert a, java.util.Set<AlertCategory> categories, boolean security, java.util.function.BooleanSupplier dayQuota) {
    if (a.openKey() == null || a.openKey().isBlank() || a.openKey().length() > 160) throw new IllegalArgumentException("openKey 必填、最多 160 个字符");
    if (a.category() == null || a.category().isBlank() || a.category().length() > 16) throw new IllegalArgumentException("category 必填、最多 16 个字符");
    LocalDateTime now = ClockConfig.utc(clock);
    // 第一句是拿名额的插入（唯一键挡重复），没有先读；名额、行、发件箱同一事务（#113 审查 🟡2）
    Boolean raised = tx.execute(s -> {
      if (!dayQuota.getAsBoolean()) return false;
      Long id = insert(a, now);
      if (id == null) return false;
      log.warn("监控提醒（{} / {}）：{}", a.category(), a.openKey(), a.titleZh());
      mail(a, categories, security);
      jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
      return true;
    });
    return Boolean.TRUE.equals(raised);
  }

  private void mail(Alert a, java.util.Set<AlertCategory> categories, boolean security) {
    List<String> to = new ArrayList<>();
    if (security) to.addAll(mailer.securityAlertEmails());
    if (categories != null) for (AlertCategory c : categories) to.addAll(recipients.emailsOf(c));
    boolean high = a.level() == Level.HIGH;
    int n = mailer.alertList(TemplateKey.MONITOR_ALERT, to, MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal")
        .put("what", a.titleZh(), a.titleEn()).put("detail", a.bodyZh(), a.bodyEn()));
    if (n == 0) log.error("监控提醒 {} 没有收件人，邮件没发出去", a.openKey());
  }

  @Override
  public List<String> openKeys(String prefix, int limit) {
    if (prefix == null || prefix.isEmpty()) throw new IllegalArgumentException("prefix 必填");
    String like = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    return jdbc.queryForList("SELECT open_key_u FROM mt_alert WHERE open_key_u LIKE ? ORDER BY open_key_u LIMIT ?", String.class, like, Math.max(1, limit));
  }

  /**
   * 插一条待处理的提醒，返回新行 id；同一 openKey 已有待处理的（撞 {@code open_key_u}）返回 null。
   * id 用 KeyHolder 从这一句的回包取（#113 审查 🟡3：事务外另发 {@code SELECT LAST_INSERT_ID()} 可能拿到连接池里另一条连接的号）。
   */
  private Long insert(Alert a, LocalDateTime now) {
    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    try {
      jdbc.update(c -> {
        java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key)"
            + " VALUES (?,?,?,?,?,?,'OPEN',?,?)", java.sql.Statement.RETURN_GENERATED_KEYS);
        ps.setString(1, a.level().name());
        ps.setString(2, a.category());
        ps.setString(3, cut(a.titleZh(), 200));
        ps.setString(4, cut(a.titleEn(), 200));
        ps.setString(5, cut(a.bodyZh(), 1000));
        ps.setString(6, cut(a.bodyEn(), 1000));
        ps.setObject(7, now);
        ps.setString(8, a.openKey());
        return ps;
      }, keys);
    } catch (DuplicateKeyException e) {
      return null;
    }
    Number key = keys.getKey();
    if (key == null) throw new IllegalStateException("mt_alert 插入没有返回自增号");
    return key.longValue();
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
    for (String category : jdbc.queryForList("SELECT DISTINCT category FROM mt_alert WHERE level = 'MEDIUM' AND open_key IS NOT NULL AND open_key NOT LIKE 'MON:%' AND mailed_at IS NULL AND status = 'OPEN'",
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
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, title_zh, title_en FROM mt_alert WHERE category = ? AND level = 'MEDIUM' AND open_key IS NOT NULL AND open_key NOT LIKE 'MON:%' AND mailed_at IS NULL"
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
