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
import org.springframework.beans.factory.annotation.Value;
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
  /** crm-proto-gap-2 新 15：没确认的提醒多久再提醒一次（从上次发信起算） */
  static final long REMIND_HOURS = 24;
  /** {@code mail_route} 里表示"安全提醒邮箱"的记号 */
  static final String ROUTE_SECURITY = "SEC";

  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final AlertRecipients recipients;
  private final TemplateMailer mailer;
  private final TransactionTemplate tx;
  /** #271 审查 🟡1：每天（UTC 自然日）再提醒最多发几封，超了这一天不再发、记一条告警日志 */
  private final int remindDailyMax;

  KeyedAlerts(JdbcTemplate jdbc, Clock clock, AlertRecipients recipients, TemplateMailer mailer, PlatformTransactionManager txm,
      @Value("${crm.mt.alert-remind-daily-max:20}") int remindDailyMax) {
    if (remindDailyMax < 1) throw new IllegalArgumentException("crm.mt.alert-remind-daily-max 至少 1");
    this.remindDailyMax = remindDailyMax;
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
    // 撞唯一键时 MySQL 只回滚这一句；不经 @Transactional 代理，异常不会把调用方的事务标成只能回滚。
    // 不在事务里时这一句自己提交，死锁可以重来（crm-keyedalerts-deadlock#1，见 deadlockRetry）
    Long id = deadlockRetry(() -> insert(a, now, AlertCategory.NORULE.name()));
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
    // crm-keyedalerts-deadlock#1：整个事务死锁就重来（只死锁、有上限，见 deadlockRetry）
    Boolean raised = deadlockRetry(() -> tx.execute(s -> {
      Long id = insert(a, now, route(categories, security));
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
    }));
    if (raised == null && mailQuota != null) {
      // 已有一条待处理的：它当初没拿到名额（mailed_at 空，只记没发）→ 另起一个事务先认领（条件更新，第一句），再拿这一小时的名额，拿到就补发；拿不到撤回认领。
      // 不放在上面插入失败的那个事务里：插重了的那句已拿着这行唯一索引的共享锁，多个实例同时再去更新同一行会互相等成死锁（MonitorDbTest 8 线程那条测出来的）
      deadlockRetry(() -> {
        tx.executeWithoutResult(s -> {
          if (jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE open_key_u = ? AND mailed_at IS NULL", now, a.openKey()) != 1) return;
          if (mailQuota.getAsBoolean()) {
            mail(a, categories, security);
          } else {
            s.setRollbackOnly();
          }
        });
        return null;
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
    Boolean raised = deadlockRetry(() -> tx.execute(s -> {
      if (!dayQuota.getAsBoolean()) return false;
      Long id = insert(a, now, route(categories, security));
      if (id == null) return false;
      log.warn("监控提醒（{} / {}）：{}", a.category(), a.openKey(), a.titleZh());
      mail(a, categories, security);
      jdbc.update("UPDATE mt_alert SET mailed_at = ? WHERE id = ?", now, id);
      return true;
    }));
    return Boolean.TRUE.equals(raised);
  }

  /** 自己开的事务遇到死锁最多试几次（crm-keyedalerts-deadlock#1；8 个实例同时插、清理线程挡住时本机 3 次不够：被判输的几方同时重来又撞在一起） */
  static final int DEADLOCK_TRIES = 5;
  /** 重来前随机等这么久（毫秒，上下限）：错开同时被判输的几方，让赢的一方先插进去提交，重来的看到已提交的 K 就只是"已有" */
  static final int BACKOFF_MIN_MS = 10;
  static final int BACKOFF_MAX_MS = 60;
  /** MySQL 的死锁错误码（等锁超时 1205 不算，照常抛） */
  static final int MYSQL_DEADLOCK = 1213;

  /**
   * 死锁整个事务重来，最多 {@link #DEADLOCK_TRIES} 次（crm-keyedalerts-deadlock#1，#224 CI 的 MonitorDbTest.twoInstancesOneAlert）。
   * <p><b>为什么会死锁</b>：提醒处理掉（ACK / 自动关）时 {@code open_key_u} 从 K 变成空，唯一索引上留下一条打了删除标记的 K，清理线程（purge）
   * 清掉之前一直在。这时几个实例同时插同一个 K：查重时各自对这些删除标记的 K 和后面的空位拿到共享的 next-key 锁（共享锁互不冲突，都拿到了），
   * 再要插进这个空位（插入意向锁）就互相等对方的共享锁，MySQL 判一方死锁、回滚它整个事务（本机拿住一个旧快照挡住 purge 复现：
   * 等锁的一方在这条唯一索引上持有 39 个 S 行锁——删除标记的 K 和最后一个空位，在等同一个空位的 X 插入意向锁）。这不是加锁顺序不一致，调不了顺序：
   * 两边只有这一句、锁的是同一段。
   * <p><b>为什么重来是对的</b>：只在这里自己开事务（或不在事务里）时才重来；这几个事务第一句就是写提醒（或拿名额），回滚掉的只有自己这一轮，
   * 表、名额、发件箱都没留下；赢的一方已经提交了 K，重来时查重看到它，按"已有一条待处理的"走（返回 false / 补发判断），结果和没撞上一样。
   * 只认 1213，有上限（{@link #DEADLOCK_TRIES} 次、每次随机等 {@link #BACKOFF_MIN_MS}～{@link #BACKOFF_MAX_MS} 毫秒，最坏多等约 0.25 秒），
   * 试满了照常抛（下一轮监控再判）。
   * <p>在调用方事务里调用（拉成交记"同一 deal 号内容不同"、账号同步）时死锁回滚的是调用方整个事务，这里不能重来，照常抛给调用方；
   * 这些调用方同一时间只有一个（租约 / 同步锁），不会几个实例同时插同一个 K。
   */
  private <T> T deadlockRetry(java.util.function.Supplier<T> work) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) return work.get();
    for (int i = 1; ; i++) {
      try {
        return work.get();
      } catch (org.springframework.dao.PessimisticLockingFailureException e) {
        if (i >= DEADLOCK_TRIES || mysqlError(e) != MYSQL_DEADLOCK) throw e;
        log.info("写提醒遇到死锁（同一 open_key 几个实例同时插），第 {} 次重来", i);
        try {
          Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(BACKOFF_MIN_MS, BACKOFF_MAX_MS + 1));
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  /** 异常链上 MySQL 的错误码；找不到回 0 */
  static int mysqlError(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.sql.SQLException q) return q.getErrorCode();
    }
    return 0;
  }

  /** 运行监控里单独用模板的几类（crm-batch-b#1：恢复数据待确认 → RESTORE_PENDING，类别名同 monitor.internal.RestorePendingCheck.T_RESTORE）；其余都用 MONITOR_ALERT */
  static TemplateKey monitorTemplate(String category) {
    return "MON_RESTORE".equals(category) ? TemplateKey.RESTORE_PENDING : TemplateKey.MONITOR_ALERT;
  }

  private void mail(Alert a, java.util.Set<AlertCategory> categories, boolean security) {
    List<String> to = new ArrayList<>();
    if (security) to.addAll(mailer.securityAlertEmails());
    if (categories != null) for (AlertCategory c : categories) to.addAll(recipients.emailsOf(c));
    boolean high = a.level() == Level.HIGH;
    int n = mailer.alertList(monitorTemplate(a.category()), to, MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal")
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
  private Long insert(Alert a, LocalDateTime now, String mailRoute) {
    org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
    try {
      jdbc.update(c -> {
        java.sql.PreparedStatement ps = c.prepareStatement("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at, open_key, mail_route)"
            + " VALUES (?,?,?,?,?,?,'OPEN',?,?,?)", java.sql.Statement.RETURN_GENERATED_KEYS);
        ps.setString(1, a.level().name());
        ps.setString(2, a.category());
        ps.setString(3, cut(a.titleZh(), 200));
        ps.setString(4, cut(a.titleEn(), 200));
        ps.setString(5, cut(a.bodyZh(), 1000));
        ps.setString(6, cut(a.bodyEn(), 1000));
        ps.setObject(7, now);
        ps.setString(8, a.openKey());
        ps.setString(9, mailRoute);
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

  /** 当初发信给谁，记进 {@code mail_route}：提醒邮箱类别按名字排序、逗号分隔，security 再加 {@link #ROUTE_SECURITY}；都没有回空（不每天再提醒） */
  static String route(java.util.Set<AlertCategory> categories, boolean security) {
    java.util.TreeSet<String> parts = new java.util.TreeSet<>();
    if (categories != null) for (AlertCategory c : categories) parts.add(c.name());
    if (security) parts.add(ROUTE_SECURITY);
    return parts.isEmpty() ? null : String.join(",", parts);
  }

  @Override
  public int remindUnacked() {
    LocalDateTime now = ClockConfig.utc(clock);
    LocalDateTime due = now.minusHours(REMIND_HOURS);
    int mails = 0;
    LocalDateTime dayStart = now.toLocalDate().atStartOfDay();
    for (String category : jdbc.queryForList("SELECT DISTINCT category FROM mt_alert WHERE status = 'OPEN' AND mail_route IS NOT NULL AND mailed_at IS NOT NULL"
        + " AND COALESCE(reminded_at, mailed_at) <= ? ORDER BY category", String.class, due)) {
      if (remindedToday(dayStart) >= remindDailyMax) {
        log.warn("没确认提醒的再提醒今天（UTC {}）已发满 {} 封，剩下的到期提醒明天再发", now.toLocalDate(), remindDailyMax);
        break;
      }
      Integer sent = deadlockRetry(() -> tx.execute(s -> {
        int n = remind(category, now, due);
        if (n < 0) s.setRollbackOnly(); // 没发出去：认领一起退回，"再提醒时刻"不动，下一轮再试
        return Math.max(n, 0);
      }));
      mails += sent == null ? 0 : sent;
    }
    return mails;
  }

  /** 今天（UTC）已经发了几封再提醒：同一封信认领的行"类别 + 再提醒时刻"相同 */
  private int remindedToday(LocalDateTime dayStart) {
    Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT DISTINCT category, reminded_at FROM mt_alert WHERE reminded_at >= ? AND reminded_at < ?) x",
        Integer.class, dayStart, dayStart.plusDays(1));
    return n == null ? 0 : n;
  }

  /** 一类：到期的先条件更新认领，认领到的合成一封；没认领到（别的实例刚发过）不发；返回 -1 表示一封也没发出去（没有收件人），调用方回滚认领 */
  private int remind(String category, LocalDateTime now, LocalDateTime due) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, level, title_zh, title_en, body_zh, body_en, created_at, mail_route FROM mt_alert WHERE category = ? AND status = 'OPEN'"
        + " AND mail_route IS NOT NULL AND mailed_at IS NOT NULL AND COALESCE(reminded_at, mailed_at) <= ? ORDER BY id", category, due);
    List<Map<String, Object>> claimed = new ArrayList<>();
    for (Map<String, Object> r : rows) {
      long id = ((Number) r.get("id")).longValue();
      if (jdbc.update("UPDATE mt_alert SET reminded_at = ?, remind_count = remind_count + 1 WHERE id = ? AND status = 'OPEN' AND COALESCE(reminded_at, mailed_at) <= ?", now, id, due) == 1) {
        claimed.add(r);
      }
    }
    if (claimed.isEmpty()) return 0;
    java.util.LinkedHashSet<String> to = new java.util.LinkedHashSet<>();
    boolean high = false;
    for (Map<String, Object> r : claimed) {
      high |= "HIGH".equals(r.get("level"));
      for (String part : String.valueOf(r.get("mail_route")).split(",")) {
        if (ROUTE_SECURITY.equals(part)) to.addAll(mailer.securityAlertEmails());
        else AlertCategory.of(part).ifPresent(c -> to.addAll(recipients.emailsOf(c)));
      }
    }
    String whatZh;
    String whatEn;
    StringBuilder zh = new StringBuilder();
    StringBuilder en = new StringBuilder();
    if (claimed.size() == 1) {
      Map<String, Object> r = claimed.get(0);
      long days = daysOpen(r, now);
      whatZh = "已经 " + days + " 天没确认：" + r.get("title_zh");
      whatEn = "Unacknowledged for " + days + " day(s): " + r.get("title_en");
      zh.append(r.get("body_zh")).append("\n这条提醒 ").append(r.get("created_at")).append("（UTC）发出，已经 ").append(days).append(" 天没确认；确认之前每天再提醒一次。");
      en.append(r.get("body_en")).append("\nRaised at ").append(r.get("created_at")).append(" UTC and unacknowledged for ").append(days)
          .append(" day(s); you will be reminded daily until it is acknowledged.");
    } else {
      long oldest = 0;
      int listed = 0;
      for (Map<String, Object> r : claimed) {
        long days = daysOpen(r, now);
        oldest = Math.max(oldest, days);
        if (listed++ >= DIGEST_MAX) continue;
        zh.append("· ").append(r.get("title_zh")).append("（已经 ").append(days).append(" 天没确认）\n");
        en.append("· ").append(r.get("title_en")).append(" (unacknowledged for ").append(days).append(" day(s))\n");
      }
      if (claimed.size() > DIGEST_MAX) {
        zh.append("……另有 ").append(claimed.size() - DIGEST_MAX).append(" 条\n");
        en.append("... and ").append(claimed.size() - DIGEST_MAX).append(" more\n");
      }
      zh.append("确认之前每天再提醒一次。");
      en.append("You will be reminded daily until they are acknowledged.");
      whatZh = claimed.size() + " 条提醒还没确认（最久的已经 " + oldest + " 天）";
      whatEn = claimed.size() + " alerts still unacknowledged (oldest: " + oldest + " day(s))";
    }
    int n = mailer.alertList(TemplateKey.MONITOR_ALERT, new ArrayList<>(to), MailVars.of().put("level", high ? "高级" : "普通", high ? "High" : "Normal")
        .put("what", whatZh, whatEn).put("detail", zh.toString().strip(), en.toString().strip()));
    if (n == 0) {
      log.error("没确认提醒的再提醒（{}）没有收件人，邮件没发出去；再提醒时刻不更新，下一轮再试", category);
      return -1;
    }
    log.info("没确认的提醒再提醒：{} 类 {} 条合成一封", category, claimed.size());
    return 1;
  }

  /** 从提醒发出到现在整整几天（不足一天按 0，到期才再提醒，所以实际至少 1） */
  private static long daysOpen(Map<String, Object> r, LocalDateTime now) {
    Object c = r.get("created_at");
    LocalDateTime created = c instanceof java.sql.Timestamp t ? t.toLocalDateTime() : (LocalDateTime) c;
    return java.time.Duration.between(created, now).toDays();
  }

  private static String cut(String s, int max) {
    if (s == null) return "";
    return s.length() <= max ? s : s.substring(0, max - 1) + "…";
  }
}
