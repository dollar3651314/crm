package app.crm.mtsync.internal;

import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.audit.Audit.Entry;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.Paging;
import app.crm.mtsync.api.GroupCoverage;
import app.crm.mtsync.api.MtAlerts;
import app.crm.mtsync.api.MtDirectory;
import app.crm.mtsync.api.MtSync;
import app.crm.recon.api.ReconDiffs;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MT5 同步与提醒（B2-2，技术方案 04-2 / 04-3）。
 *
 * <p><b>本方操作不算异常</b>：开户、改杠杆成功时先 {@link #noteLocalChange} 记一条 source=CRM 的待对账记录；下一轮同步看到同样的变化就把它认掉（ACK），
 * 不再生成外部改动提醒。对不上或没记录的变化才是 MT5 外部改动。
 *
 * <p><b>分级</b>：余额、信用变动 = 红（HIGH，逐条）；组、杠杆 = 黄（MEDIUM，1 小时内同类合并到一条）。超过 24 小时未处理由列表查询算“超时”，
 * 不改库里的状态（状态只有 NEW / ACK / IGNORED）。
 *
 * <p><b>事务</b>：整轮同步一个事务；中途失败整轮回滚，{@code mt_sync_run} 用单独一条 FAILED 记录（写在同一个事务外，保证失败也看得到）。
 *
 * <p><b>组变更段、未配返佣</b>（第 5 批 B5-5）：同步事务提交以后由 {@link GroupSegments#reconcileAll()} 按快照补写组变更段（发现改组 → 关旧段、开新段）；
 * 同步发现新组（不是第一次建档）→ 变更记录一行，新组没配返佣 → 中级提醒"新增用户组·未配返佣"（AC-08-01）；开户落快照时写第一段，开户的组没配返佣 → 提醒（AC-03-07）。
 */
@Service
public class MtSyncService implements MtSync {
  private static final Logger log = LoggerFactory.getLogger(MtSyncService.class);
  /** 本方操作和同步之间的对账窗口：10 分钟内同 login、同字段、同新值的 CRM 记录算本方操作 */
  static final int LOCAL_WINDOW_MINUTES = 10;
  /** 黄提醒同类合并窗口 */
  static final int MERGE_MINUTES = 60;
  public static final int ALERT_OVERDUE_HOURS = 24;
  /**
   * 账号数异常（crm-mt5-sync-guard#1）："少了一半"只在上次成功拉到的受管账号 ≥ 这个数时判（账号很少时少一两个就过半，不算异常，走"个别账号消失"）。
   * 另一条：MT5 一个账号都没给、crm 里有账号 → 异常。阈值写在项目地图"不能破坏的约定"和项目索引。
   */
  static final int ANOMALY_MIN_LAST = 4;
  /** 提醒、失败原因里最多列出多少个"crm 有、MT5 没有"的登录号 */
  static final int MISSING_LIST_MAX = 20;
  static final String ALERT_COUNT = "SYNC_COUNT";
  static final String ALERT_GONE = "MT5_GONE";

  private final JdbcTemplate jdbc;
  private final MtDirectory dir;
  private final Audit audit;
  private final Clock clock;
  private final TransactionTemplate tx;
  private final GroupSegments segments;
  private final MtAlerts alerts;
  private final GroupCoverage coverage;
  private final ReconDiffs reconDiffs;
  private final MtBaselineService baselines;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final ExecutorService async = Executors.newSingleThreadExecutor(r -> new Thread(r, "mt-sync"));

  public MtSyncService(JdbcTemplate jdbc, MtDirectory dir, Audit audit, Clock clock, org.springframework.transaction.PlatformTransactionManager txm,
      GroupSegments segments, MtAlerts alerts, GroupCoverage coverage, ReconDiffs reconDiffs,
      @org.springframework.context.annotation.Lazy MtBaselineService baselines) {
    this.baselines = baselines;
    this.segments = segments;
    this.reconDiffs = reconDiffs;
    this.alerts = alerts;
    this.coverage = coverage;
    this.jdbc = jdbc;
    this.dir = dir;
    this.audit = audit;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  // ------------------------------------------------------------------ 同步

  @Override
  public Run sync(String trigger) {
    if (!running.compareAndSet(false, true)) {
      // AC-08-57：定时任务到点时手动同步还在跑——这一轮跳过（不两个同时跑），变更记录留一条"跳过（手动同步进行中）"
      if ("SCHEDULE".equals(trigger)) {
        LocalDateTime now = ClockConfig.utc(clock);
        jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at, handled_at)"
            + " VALUES ('SYNC',NULL,'schedule',NULL,'SKIPPED','CRM','LOW','ACK',?,?)", now, now);
        return new Run(0, "SCHEDULE", 0, 0, 0, 0, "SKIPPED", "手动同步进行中");
      }
      throw new app.crm.common.error.BizException(409, "SYNC_RUNNING", "同步正在跑，稍后再试");
    }
    try {
      return syncOnce(trigger);
    } finally {
      running.set(false);
    }
  }

  /**
   * 后台“立即同步”：只落 RUNNING 记录就返回，真正同步在后台线程（🟡9）。
   * 落 RUNNING 失败、或交给后台线程失败时，互斥标记在 finally 里复位（不然以后每次都 409 SYNC_RUNNING，直到重启）；
   * 交出去以后由后台线程跑完复位。互斥只在本进程内（AtomicBoolean），多实例的局限见项目地图"已知限制"。
   */
  public Run syncAsync() {
    return syncAsync(null);
  }

  /**
   * 同上，带点"立即同步"的员工：跑完在变更记录里记一条"手动同步"（谁、何时、结果；R-08-11、AC-08-02）——
   * kind = SYNC、login 为空、after_value = OK / FAILED、handled_by = 这位员工、状态直接是已处理（ACK，不进对账、不出提醒）。
   */
  public Run syncAsync(Long staffId) {
    if (!running.compareAndSet(false, true)) throw new app.crm.common.error.BizException(409, "SYNC_RUNNING", "同步正在跑，稍后再试");
    boolean handedOver = false;
    try {
      LocalDateTime now = ClockConfig.utc(clock);
      jdbc.update("INSERT INTO mt_sync_run (trigger_kind, started_at, result) VALUES ('MANUAL',?,'RUNNING')", now);
      long runId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
      async.submit(() -> {
        try {
          syncInBackground(runId, staffId);
        } finally {
          running.set(false);
        }
      });
      handedOver = true;
      return new Run(runId, "MANUAL", 0, 0, 0, 0, "RUNNING", null);
    } finally {
      if (!handedOver) running.set(false);
    }
  }

  private void syncInBackground(long runId, Long staffId) {
    String result;
    try {
      Counters c = tx.execute(st -> syncInTx(runId));
      afterSync();
      jdbc.update("UPDATE mt_sync_run SET finished_at=?, accounts=?, groups_count=?, symbols_count=?, changes_count=?, result='OK' WHERE id=?",
          ClockConfig.utc(clock), c.accounts, c.groups, c.symbols, c.changes, runId);
      result = "OK";
      baselines.closeStaleApprovals();
    } catch (RuntimeException e) {
      String msg = safeFailure(e);
      if (msg.length() > 480) msg = msg.substring(0, 480);
      jdbc.update("UPDATE mt_sync_run SET finished_at=?, result='FAILED', error=?, half_pulled=? WHERE id=?", ClockConfig.utc(clock), msg, halfPulled(e), runId);
      if (e instanceof AccountCountAnomaly a) afterAnomaly(a);
      baselines.closeStaleApprovals();
      // 和定时同步一样记一行（crm-clock-millis#1：以前后台"立即同步"失败不打日志，CI 上看不出同步记录的状态）
      log.warn("MT5 同步失败（后台立即同步）：{}", msg);
      result = "FAILED";
    }
    if (staffId != null) {
      LocalDateTime now = ClockConfig.utc(clock);
      jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, order_ref, severity, status, detected_at, handled_by, handled_at)"
          + " VALUES ('SYNC',NULL,'manual',NULL,?,'CRM',?,'LOW','ACK',?,?,?)", result, "RUN#" + runId, now, staffId, now);
    }
  }

  private Run syncOnce(String trigger) {
    LocalDateTime now = ClockConfig.utc(clock);
    String kind = "MANUAL".equals(trigger) ? "MANUAL" : "SCHEDULE";
    jdbc.update("INSERT INTO mt_sync_run (trigger_kind, started_at, result) VALUES (?,?,?)", kind, now, "RUNNING");
    long runId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    try {
      Counters c = tx.execute(st -> syncInTx(runId));
      afterSync();
      jdbc.update("UPDATE mt_sync_run SET finished_at=?, accounts=?, groups_count=?, symbols_count=?, changes_count=?, result='OK' WHERE id=?",
          ClockConfig.utc(clock), c.accounts, c.groups, c.symbols, c.changes, runId);
      baselines.closeStaleApprovals();
      return new Run(runId, kind, c.accounts, c.groups, c.symbols, c.changes, "OK", null);
    } catch (RuntimeException e) {
      // 同步失败：整轮已回滚，单独记 FAILED；给后台看的只有一句话，不带堆栈、不带 SQL（🟢2）
      String msg = safeFailure(e);
      if (msg.length() > 480) msg = msg.substring(0, 480);
      jdbc.update("UPDATE mt_sync_run SET finished_at=?, result='FAILED', error=?, half_pulled=? WHERE id=?", ClockConfig.utc(clock), msg, halfPulled(e), runId);
      if (e instanceof AccountCountAnomaly a) afterAnomaly(a);
      baselines.closeStaleApprovals();
      log.warn("MT5 同步失败：{}", msg);
      return new Run(runId, kind, 0, 0, 0, 0, "FAILED", msg);
    }
  }

  @Override
  public java.util.Optional<LocalDateTime> lastOkAt() {
    // 按 id 倒着找第一条 OK（主键倒序，和"上次成功拉到的账号数"同一个写法）；RUNNING / FAILED 不算
    return jdbc.queryForList("SELECT finished_at FROM mt_sync_run WHERE result='OK' ORDER BY id DESC LIMIT 1", LocalDateTime.class).stream().findFirst();
  }

  @Override
  public boolean failedSince(LocalDateTime since) {
    // started_at 有索引；只要有一条就行
    return !jdbc.queryForList("SELECT 1 FROM mt_sync_run WHERE started_at >= ? AND result='FAILED' LIMIT 1", Integer.class, since).isEmpty();
  }

  /** crm-sync-baseline#1：这一轮是"少了一半"作废的 → 记下这一轮 crm 管的账号数（发起新基线时抄下、放行时要和它相等）；别的失败记 null */
  private static Integer halfPulled(RuntimeException e) {
    return e instanceof AccountCountAnomaly a && a.half ? a.pulled : null;
  }

  /** 后台失败原因只放异常类别或一句人话；SQL 片段、堆栈行、驱动技术信息不带进 mt_sync_run.error（🟢2） */
  private static String safeFailure(RuntimeException e) {
    String raw = e.getMessage();
    if (raw != null && !raw.isBlank() && looksHuman(raw)) return raw.trim();
    return e.getClass().getSimpleName();
  }

  private static boolean looksHuman(String s) {
    String t = s.toLowerCase(java.util.Locale.ROOT);
    if (t.matches(".*(select |insert into|update |delete from| where | join | at org\\.|at java\\.|sqlstate|syntax error| CommunicationsException|Communications link).*")) return false;
    for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= 0x4E00) return true;
    return false;
  }

  private record Counters(int accounts, int groups, int symbols, int changes) {}

  /**
   * 这一轮拉到的账号数异常（crm-mt5-sync-guard#1）：在同步事务里抛出 → 整轮回滚、镜像不动；任务记"失败"、原因以"账号数异常"开头
   * （不加新状态：需求 8.3 只有成功 / 失败，R-08-02 中途出错整次作废）。回滚以后 {@link #afterAnomaly} 再把"crm 有、MT5 没有"的账号标成取不到、出高级提醒。
   */
  static final class AccountCountAnomaly extends RuntimeException {
    final transient List<Long> missing;
    final int pulled;
    final Integer last;
    final int crm;
    /** crm-sync-baseline#1：是"少了一半"那一条（不是"一个账号都没给"）；只有这一条能以本轮为新基线 */
    final boolean half;

    AccountCountAnomaly(String message, List<Long> missing, int pulled, Integer last, int crm, boolean half) {
      super(message);
      this.half = half;
      this.missing = missing;
      this.pulled = pulled;
      this.last = last;
      this.crm = crm;
    }
  }

  /**
   * 异常的理由；不异常回 null。pulledAll = MT5 给的全部账号数，managed = 其中 crm 管的（记进 mt_sync_run.accounts 的那个数），
   * missing = crm 有、这轮 MT5 没给的个数。"少一半"只在确实有 crm 的账号没给时才算：crm 的账号 MT5 一个不少地给了，数变少只能是 crm 这边的行少了
   * （例如恢复了旧备份），不是 MT5 取数出错
   */
  static String anomaly(int pulledAll, int managed, Integer lastOk, int crmAccounts, int missing) {
    if (pulledAll == 0 && crmAccounts > 0) return "本轮从 MT5 拉到 0 个账号，crm 里有 " + crmAccounts + " 个";
    if (missing > 0 && lastOk != null && lastOk >= ANOMALY_MIN_LAST && managed * 2 < lastOk) {
      return "本轮拉到 " + managed + " 个账号，比上次成功的 " + lastOk + " 个少了一半以上";
    }
    return null;
  }

  static String listLogins(List<Long> logins) {
    if (logins.isEmpty()) return "无";
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < logins.size() && i < MISSING_LIST_MAX; i++) b.append(i == 0 ? "" : "、").append(logins.get(i));
    if (logins.size() > MISSING_LIST_MAX) b.append(" 等 ").append(logins.size()).append(" 个");
    return b.toString();
  }

  /**
   * crm-sync-baseline#1：这一轮"少了一半"、有一条已确认的新基线 → 用掉它（条件更新，改到了才算），这一轮照常同步；返回基线 id，没有已确认的回 null。
   * 和同步同一个事务：同步回滚，基线还是"已确认"。用掉时写高危审计（系统）+ 高级安全提醒（MONITOR_ALERT，发 SECURITY_ALERT_EMAILS）。
   * 只用条件更新、不加锁读（同一时刻只有一条没结束的基线，由 uk_mt_sync_baseline_open 挡）
   */
  private Long useBaseline(long runId, String why, int pulled, Integer last, List<Long> missing, LocalDateTime now) {
    // #234 审查 🔴2 c / 🟡1：只放行和发起那一轮账号数一样的（审批单写的是那一次）；账号数不同是另一次变少，照旧作废、基线留着
    List<Long> ids = jdbc.queryForList("SELECT id FROM mt_sync_baseline WHERE status='CONFIRMED' AND pulled=?", Long.class, pulled);
    if (ids.isEmpty()) return null;
    long id = ids.get(0);
    if (jdbc.update("UPDATE mt_sync_baseline SET status='USED', open_flag=NULL, finished_at=?, used_run_id=? WHERE id=? AND status='CONFIRMED'", now, runId, id) != 1) {
      return null;
    }
    String lastText = last == null ? "没有" : String.valueOf(last);
    Map<String, Object> after = new java.util.LinkedHashMap<>();
    after.put("status", "USED");
    after.put("syncRun", runId);
    after.put("pulled", pulled);
    after.put("lastOk", lastText);
    after.put("missing", missing.size());
    audit.write(new Audit.Entry(Audit.Actor.system(), "风控", "mt_sync_baseline", String.valueOf(id), "按新基线通过同步", Map.of("status", "CONFIRMED"), after,
        Map.of("anomaly", why), null, null, true));
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, MtBaselineService.ALERT, MtBaselineService.ALERT + ":USED:" + id,
        "MT5 同步已按新基线通过", "MT5 sync passed on the new baseline",
        "已确认的\"以本轮为新基线\"（第 " + id + " 条）已用掉：这一轮从 MT5 拉到 " + pulled + " 个账号（上次成功 " + lastText + " 个），照实际数同步，其余账号的余额恢复更新；"
            + "crm 有、MT5 没有的 " + missing.size() + " 个账号后台照旧标\"MT5 缺失\"、门户显示\"未同步 / 取不到\"：" + listLogins(missing) + "。以后按这一轮的账号数判断。",
        "The confirmed new baseline (#" + id + ") was used: this run got " + pulled + " accounts from MT5 (last successful run " + lastText + ") and synced"
            + " with the actual count; other balances update again. " + missing.size() + " accounts in crm but not in MT5 stay \"Missing in MT5\" in the admin and \"not synced\" in the portal."),
        java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
    return id;
  }

  /** crm-sync-baseline#1：这一轮没少一半、同步成功 → 没结束的基线（等确认的、已确认的）都用不上，作废（#234 审查 🔴2 b；和同步同一个事务） */
  private void expireBaseline(LocalDateTime now) {
    baselines.expire(null, "这一轮同步成功、账号数没有异常，用不上");
  }

  /** 把这些登录号标成"在 MT5 找不到"（已经标过的不动）；返回这次新标上的 */
  private List<Long> markMissing(List<Long> logins, LocalDateTime now) {
    List<Long> fresh = new ArrayList<>();
    for (Long l : logins) if (jdbc.update("UPDATE mt_account SET missing_since=? WHERE login=? AND missing_since IS NULL", now, l) == 1) fresh.add(l);
    return fresh;
  }

  /** 同步事务已回滚：另开事务把"crm 有、MT5 没有"的账号标成取不到，出一条高级提醒（同一件事待处理时只一条）；写不上只记日志 */
  private void afterAnomaly(AccountCountAnomaly e) {
    try {
      tx.executeWithoutResult(st -> {
        LocalDateTime now = ClockConfig.utc(clock);
        markMissing(e.missing, now);
        // #234 复审 🔴1 a：又是"少了一半"、但账号数和没结束的基线不一样 → 那条基线管不了这一次，作废（同步事务已回滚，这里单独写），允许重新发起
        if (e.half) baselines.expire(e.pulled, "这一轮又是账号变少，但拉到 " + e.pulled + " 个账号，和发起时的数不一样，这条基线管不了这一次");
        String last = e.last == null ? "没有" : String.valueOf(e.last);
        alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_COUNT, "MT5SYNC:COUNT", "MT5 同步账号数异常，本轮作废",
            "MT5 sync account count abnormal, run discarded",
            "账号同步从 MT5 拉到 " + e.pulled + " 个账号（上次成功 " + last + " 个，crm 里 " + e.crm + " 个），判为异常：这一轮作废，crm 里的余额、组、杠杆都没改。"
                + "crm 有、MT5 没有的 " + e.missing.size() + " 个账号：" + listLogins(e.missing) + "；后台标\"MT5 缺失\"，门户余额显示\"未同步 / 取不到\"。"
                + "请核对 MT5 服务器、网关配置是不是换了或出了问题；恢复正常后下一轮同步自动恢复显示，再点\"已处理\"。",
            "The account sync got " + e.pulled + " accounts from MT5 (last successful run " + last + ", crm has " + e.crm + "), which is abnormal: the run was"
                + " discarded and no balance, group or leverage in crm was changed. " + e.missing.size() + " accounts are in crm but not in MT5; the admin marks"
                + " them \"Missing in MT5\" and the portal shows their balances as \"not synced\". Check whether the MT5 server or the gateway settings changed; the next normal sync"
                + " restores them, then mark this alert handled."),
            java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
      });
    } catch (RuntimeException ex) {
      log.error("MT5 同步账号数异常的提醒没写上：{}", ex.toString(), ex);
    }
  }

  /**
   * 个别账号在 MT5 找不到（没到异常阈值）：这一轮新标上的合成一条高级提醒（#226 审查 🟡2：以前每个账号一条一封信）。
   * open_key 按这一轮的时刻，已经标过的账号以后不再提醒；在同步事务里写
   */
  private void goneAlert(List<Long> logins, LocalDateTime now) {
    String list = listLogins(logins);
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT_GONE, "MT5GONE:" + now, cut("MT5 里找不到 " + logins.size() + " 个账号：" + list),
        cut(logins.size() + " account(s) not found in MT5: " + list),
        "账号同步时 MT5 里没有 crm 记着的 " + logins.size() + " 个账号：" + list + "。后台标成\"MT5 缺失\"，门户余额显示\"未同步 / 取不到\"；crm 里的账号和旧快照不自动删除。"
            + "请运维核对它们是不是在 MT5 后台被删了、或换到了别的服务器；账号在 MT5 再出现时下一轮同步自动恢复显示，再点\"已处理\"。",
        "The account sync did not find " + logins.size() + " account(s) that crm has in MT5: " + list + ". The admin marks them \"Missing in MT5\" and the portal"
            + " shows their balances as \"not synced\"; the accounts and the old snapshot in crm are not deleted automatically. Check whether they were deleted in the MT5 back office or moved to"
            + " another server; the next sync restores them once they are back, then mark this alert handled."),
        java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
  }

  /** 同步事务提交以后：按快照补写组变更段（B183）。写段失败不算这轮同步失败（快照已经落了），下一轮再补 */
  private void afterSync() {
    try {
      int n = segments.reconcileAll();
      if (n > 0) log.info("MT5 同步：{} 个账号改组，已写组变更段", n);
    } catch (RuntimeException e) {
      log.error("MT5 同步后写组变更段失败（下一轮再补）：{}", e.toString(), e);
    }
  }

  private Counters syncInTx(long runId) {
    LocalDateTime now = ClockConfig.utc(clock);
    List<MtDirectory.Group> groups = dir.groups();
    // 第 5 批 B5-5（AC-08-01、R-08-13）：镜像里原来没有的组 = 新增用户组（镜像一个组都没有时是第一次建档，不报）
    java.util.Set<String> knownGroups = new java.util.HashSet<>(jdbc.queryForList("SELECT name FROM mt_group", String.class));
    for (MtDirectory.Group g : groups) {
      if (!knownGroups.isEmpty() && !knownGroups.contains(g.name())) newGroup(g.name(), now);
      jdbc.update("INSERT INTO mt_group (name, currency, synced_at) VALUES (?,?,?) ON DUPLICATE KEY UPDATE currency=VALUES(currency), synced_at=VALUES(synced_at)",
          g.name(), g.currency(), now);
    }
    List<MtDirectory.Symbol> symbols = dir.symbols();
    // crm-proto-gap-2 H16：记合约大小；镜像里原来没有的品种记 first_seen_at（镜像一个品种都没有时是第一次建档，不记，同"新增用户组"）；
    // 说明 / 路径 / 小数位 / 合约大小变了记 changed_at。changed_at 写在 UPDATE 列表最前面：MySQL 按顺序赋值，这时比的还是改前的值。
    // 这一轮没读到合约大小（网关没给）不算变化、也不把已有的抹掉；以前没有（升级后第一次补上）也不算变化
    boolean firstBuild = jdbc.queryForObject("SELECT COUNT(*) FROM mt_symbol", Long.class) == 0;
    for (MtDirectory.Symbol s : symbols) {
      jdbc.update("INSERT INTO mt_symbol (symbol, description, path, digits, contract_size, first_seen_at, synced_at) VALUES (?,?,?,?,?,?,?)"
          + " ON DUPLICATE KEY UPDATE changed_at=IF(description <=> VALUES(description) AND path <=> VALUES(path) AND digits <=> VALUES(digits)"
          + " AND (VALUES(contract_size) IS NULL OR contract_size IS NULL OR contract_size = VALUES(contract_size)), changed_at, VALUES(synced_at)),"
          + " description=VALUES(description), path=VALUES(path), digits=VALUES(digits), contract_size=COALESCE(VALUES(contract_size), contract_size),"
          + " synced_at=VALUES(synced_at), deleted_at=NULL",
          s.symbol(), s.description(), s.path(), s.digits(), s.contractSize(), firstBuild ? null : now, now);
    }
    // R-08-09、AC-08-53（第 5 批 B5-1）：这一轮 MT5 没给的品种标"已删除"（方案里配过它的格子显示"失效"、新建格子不能选）；再出现时上面清掉。
    // MT5 一个品种都没给（多半是取数出错）时不标，免得把全部品种标成已删除
    if (!symbols.isEmpty()) {
      jdbc.update("UPDATE mt_symbol SET deleted_at = ? WHERE deleted_at IS NULL AND synced_at < ?", now, now);
    }
    List<MtDirectory.Account> all = dir.accounts();
    List<MtDirectory.Account> accounts = all;
    // 🟡8：受管的 = 在我方账号类型的组里，或者已经在 mt_account 里（被 MT5 后台挪到别的组的老账号照样比对，组变化要报出来）
    TypeMap types = typeMap();
    java.util.Set<Long> known = new java.util.HashSet<>(jdbc.queryForList("SELECT login FROM mt_account", Long.class));
    if (!types.byGroup.isEmpty()) accounts = accounts.stream().filter(a -> types.byGroup.containsKey(a.group()) || known.contains(a.login())).toList();
    // crm-mt5-sync-guard#1：crm 有、MT5 没有的账号（MT5 给的是全部组的账号，user/logins group=*）
    java.util.Set<Long> pulled = new java.util.HashSet<>();
    for (MtDirectory.Account a : all) pulled.add(a.login());
    // #226 审查 🟡3：只看 ACTIVE 的（MT5 侧禁用的 DISABLED 不算"crm 有、MT5 没有"，也不算进 crm 的账号数）
    java.util.Set<Long> active = new java.util.HashSet<>(jdbc.queryForList("SELECT login FROM mt_account WHERE status='ACTIVE'", Long.class));
    List<Long> missing = active.stream().filter(l -> !pulled.contains(l)).sorted().toList();
    // 拉到的账号数异常（0 个，或比上次成功少一半以上）→ 整轮作废（抛出 = 回滚，组、品种的改动也不留）
    List<Integer> lastOk = jdbc.queryForList("SELECT accounts FROM mt_sync_run WHERE result='OK' ORDER BY id DESC LIMIT 1", Integer.class);
    Integer last = lastOk.isEmpty() ? null : lastOk.get(0);
    String why = anomaly(all.size(), accounts.size(), last, active.size(), missing.size());
    // crm-sync-baseline#1：已确认"以本轮为新基线"的，这一轮"少了一半"照 MT5 实际数通过（"一个账号都没给"不放过）；没少一半的，确认的基线用不上、作废
    if (why != null && !all.isEmpty()) {
      Long b = useBaseline(runId, why, accounts.size(), last, missing, now);
      if (b != null) why = null;
    } else if (why == null) {
      expireBaseline(now);
    }
    if (why != null) {
      throw new AccountCountAnomaly("账号数异常：" + why + "；这一轮作废，crm 里的数据没改。crm 有、MT5 没有的 " + missing.size() + " 个：" + listLogins(missing),
          missing, accounts.size(), last, active.size(), !all.isEmpty());
    }
    // 个别账号消失（没到阈值）：照常同步其余账号；消失的标成取不到、新消失的每个出一条高级提醒
    // #226 审查 🟡2：这一轮新标上的合成一条提醒（一封信），不再每个账号一封
    List<Long> fresh = markMissing(missing, now);
    if (!fresh.isEmpty()) goneAlert(fresh, now);
    // 待对账的不明账号每个只留一条还没处理的 RECON 记录（🟡8：以前每轮都插一条）
    java.util.Set<Long> reconOpen = new java.util.HashSet<>(
        jdbc.queryForList("SELECT DISTINCT login FROM mt_change WHERE source='RECON' AND status='NEW'", Long.class));
    // 第一次同步是建档：只落快照，不把全部老账号当成"刚出现"报一遍
    boolean first = count("SELECT COUNT(*) FROM mt_sync_run WHERE result='OK'") == 0;
    int changes = 0;
    for (MtDirectory.Account a : accounts) changes += apply(a, now, first, types, reconOpen);
    return new Counters(accounts.size(), groups.size(), symbols.size(), changes);
  }

  /** 新增用户组：变更记录一行；没配返佣 → 中级提醒"新增用户组·未配返佣"（同一个组还开着就不再提醒） */
  private void newGroup(String name, LocalDateTime now) {
    jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('GROUP',NULL,'new_group',NULL,?,'MT5','MEDIUM','NEW',?)",
        cut(name), now);
    long changeId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    audit.write(new Entry(Actor.system(), "风控", "mt_change", String.valueOf(changeId), "记录 MT5 变更", Map.of(), Map.of("after", name),
        Map.of("kind", "GROUP", "field", "new_group"), null, null, false));
    if (coverage.configured(name)) return;
    alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", "NEWGROUP:" + name, "新增用户组·未配返佣：" + name, "New group without rebate rules: " + name,
        "MT5 新增了用户组 " + name + "，返佣方案里还没有这个组。这个组里账号的成交会写 0.00「未配返佣」明细；请到返佣方案配好后点「已处理」。",
        "MT5 has a new group " + name + " that no rebate plan covers yet. Trades in it get 0.00 \"no rebate rule\" items. Configure it in the rebate plans, then mark this alert handled."));
  }

  /** 我方账号类型：组 → 类型码（同一个组配了几个类型时取排序最前的），类型码 → 组 */
  private record TypeMap(Map<String, String> byGroup, Map<String, String> groupOf) {
    /** 账号现在的组对应的类型码：原来的类型还是这个组就不动，否则换成这个组的类型；组不是我方类型的 → null */
    String codeFor(String group, String current) {
      if (current != null && java.util.Objects.equals(groupOf.get(current), group)) return current;
      return byGroup.get(group);
    }
  }

  private TypeMap typeMap() {
    Map<String, String> byGroup = new LinkedHashMap<>();
    Map<String, String> groupOf = new LinkedHashMap<>();
    jdbc.query("SELECT code, mt_group FROM mt_account_type ORDER BY sort, code", rs -> {
      groupOf.put(rs.getString(1), rs.getString(2));
      byGroup.putIfAbsent(rs.getString(2), rs.getString(1));
    });
    return new TypeMap(byGroup, groupOf);
  }

  /** 一个账号：新号插入；老号逐字段比对。返回值是本轮认掉的变更条数（含本方操作） */
  private int apply(MtDirectory.Account a, LocalDateTime now, boolean first, TypeMap types, java.util.Set<Long> reconOpen) {
    Map<String, Object> old = jdbc.query("SELECT group_name, leverage, balance, credit, account_type_code FROM mt_account WHERE login = ?",
        rs -> {
          if (!rs.next()) return null;
          Map<String, Object> m = row(rs.getString(1), rs.getObject(2), rs.getBigDecimal(3), rs.getBigDecimal(4));
          m.put("type", rs.getString(5));
          return m;
        }, a.login());
    if (old == null) {
      if (!first) {
        // 🟡8：不认识的账号不自动建档、不直接告警，写待对账差量（source=RECON），由人工/对账批处理；同一个号还有没处理的就不再插
        if (reconOpen.add(a.login())) {
          jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, status, detected_at) VALUES ('ACCOUNT',?,'login',NULL,?,'RECON','LOW','NEW',?)",
              a.login(), String.valueOf(a.login()), now);
        }
        // 第 6 批 B6-2（R-08-07、AC-08-06、AC-08-60）：对账差异"crm 没有这个账号"，每轮都记——没处理完之前同一个账号只一条
        // （open_login 唯一键，跨日也只更新次数）；服务器日取这一轮的；crm 不管的组上面已经筛掉了
        reconDiffs.recordWithoutCustomer(new ReconDiffs.NewDiff(app.crm.common.time.ServerTime.serverDay(clock.instant()), ReconDiffs.PARTY_MT5, ReconDiffs.UNKNOWN_LOGIN,
            String.valueOf(a.login()), null, null, null, null, null, "账号同步：MT5 组 " + a.group() + " 里有账号 " + a.login() + "，crm 没有这个账号（不自动建档）",
            a.login(), null, null));
        return 0;
      }
      jdbc.update("INSERT INTO mt_account (login, account_type_code, group_name, leverage, balance, credit, status, opened_at, synced_at) VALUES (?,?,?,?,?,?,?,?,?)",
          a.login(), types.codeFor(a.group(), null), a.group(), a.leverage(), a.balance(), a.credit(), "ACTIVE", a.openedAt(), now);
      return 0;
    }
    int n = 0;
    n += diff("GROUP", a.login(), "group", (String) old.get("group_name"), a.group(), "MEDIUM", "账号组被改");
    n += diff("LEVERAGE", a.login(), "leverage", str(old.get("leverage")), str(a.leverage()), "MEDIUM", "杠杆被改");
    // 🔴C：余额、信用只更新快照，不生成变更/提醒（4.2 日对账负责）
    // 🔴B：账号类型跟着组走（MT5 后台改了组，类型码换成新组对应的我方类型；不是我方类型的组 → 空）
    // missing_since 清空：账号在 MT5 又出现了（crm-mt5-sync-guard#1）
    jdbc.update("UPDATE mt_account SET account_type_code=?, group_name=?, leverage=?, balance=?, credit=?, synced_at=?, missing_since=NULL WHERE login=?",
        types.codeFor(a.group(), (String) old.get("type")), a.group(), a.leverage(), a.balance(), a.credit(), now, a.login());
    return n;
  }

  private int diff(String kind, long login, String field, String before, String after, String severity, String whatZh) {
    if (java.util.Objects.equals(before, after)) return 0;
    if (consumeLocal(kind, login, field, after) != null) return 1; // 本方操作：认掉，不告警
    record(kind, login, field, before, after, severity, whatZh);
    return 1;
  }

  /** 有对应的本方记录就认掉（ACK）并返回单号；没有返回 null */
  private String consumeLocal(String kind, long login, String field, String after) {
    LocalDateTime since = ClockConfig.utc(clock).minusMinutes(LOCAL_WINDOW_MINUTES);
    List<Map<String, Object>> hits = jdbc.query("SELECT id, order_ref FROM mt_change WHERE source='CRM' AND status='NEW' AND kind=? AND login=? AND field=?"
        + " AND after_value <=> ? AND detected_at >= ? ORDER BY id DESC LIMIT 1",
        (rs, i) -> Map.of("id", rs.getLong(1), "ref", rs.getString(2) == null ? "" : rs.getString(2)), kind, login, field, after, since);
    if (hits.isEmpty()) return null;
    long id = (Long) hits.get(0).get("id");
    jdbc.update("UPDATE mt_change SET status='ACK', handled_at=? WHERE id=?", ClockConfig.utc(clock), id);
    return (String) hits.get(0).get("ref");
  }

  private void record(String kind, long login, String field, String before, String after, String severity, String whatZh) {
    LocalDateTime now = ClockConfig.utc(clock);
    Alert alert = "HIGH".equals(severity) ? null : mergeTarget(kind);
    jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, severity, alert_id, status, detected_at)"
        + " VALUES (?,?,?,?,?,?,?,?,?,?)", kind, login, field, cut(before), cut(after), "MT5", severity, alert == null ? null : alert.id, "NEW", now);
    long changeId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    if (alert == null) alert = newAlert(kind, severity, login, field, before, after, whatZh, now);
    else jdbc.update("UPDATE mt_alert SET status='OPEN' WHERE id=?", alert.id); // 合并：主人还开着
    jdbc.update("UPDATE mt_change SET alert_id=? WHERE id=?", alert.id, changeId);
    audit.write(new Entry(Actor.system(), "风控", "mt_change", String.valueOf(changeId), "记录 MT5 变更",
        Map.of("before", before == null ? "" : before), Map.of("after", after == null ? "" : after),
        Map.of("kind", kind, "login", login, "severity", severity, "alert", alert.id), null, null, "HIGH".equals(severity)));
  }

  private record Alert(long id) {}

  /** 黄提醒 1 小时内同类合并：找最近一条还没关的同类主提醒 */
  private Alert mergeTarget(String kind) {
    LocalDateTime since = ClockConfig.utc(clock).minusMinutes(MERGE_MINUTES);
    List<Long> ids = jdbc.query("SELECT id FROM mt_alert WHERE level='MEDIUM' AND category=? AND status='OPEN' AND merged_into IS NULL AND created_at >= ?"
        + " ORDER BY id DESC LIMIT 1", (rs, i) -> rs.getLong(1), categoryOf(kind), since);
    return ids.isEmpty() ? null : new Alert(ids.get(0));
  }

  private Alert newAlert(String kind, String severity, long login, String field, String before, String after, String whatZh, LocalDateTime now) {
    String cat = categoryOf(kind);
    String titleZh = "MT5：" + whatZh;
    String titleEn = "MT5: " + switch (kind) {
      case "BALANCE" -> "balance changed directly";
      case "CREDIT" -> "credit changed directly";
      case "LEVERAGE" -> "leverage changed";
      case "GROUP" -> "account group changed";
      default -> "account appeared";
    };
    String bodyZh = "账号 " + login + " 的" + fieldNameZh(field) + "从 " + show(before) + " 变成 " + show(after) + "（" + whatZh + "）。";
    String bodyEn = "Account " + login + ": " + field + " changed from " + show(before) + " to " + show(after) + ".";
    jdbc.update("INSERT INTO mt_alert (level, category, title_zh, title_en, body_zh, body_en, status, created_at) VALUES (?,?,?,?,?,?,?,?)",
        severity, cat, titleZh, titleEn, cut(bodyZh), cut(bodyEn), "OPEN", now);
    return new Alert(jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class));
  }

  @Override
  @Transactional
  public void noteLocalChange(String kind, long login, String field, String before, String after, String ref) {
    jdbc.update("INSERT INTO mt_change (kind, login, field, before_value, after_value, source, order_ref, severity, status, detected_at)"
        + " VALUES (?,?,?,?,?,?,?,?,?,?)", kind, login, field, cut(before), cut(after), "CRM", cut(ref),
        "BALANCE".equals(kind) || "CREDIT".equals(kind) ? "HIGH" : "MEDIUM", "NEW", ClockConfig.utc(clock));
  }

  @Override
  @Transactional
  public void voidLocalChanges(String ref) {
    if (ref == null || ref.isBlank()) return;
    jdbc.update("UPDATE mt_change SET status='IGNORED', handled_at=? WHERE source='CRM' AND order_ref=? AND status='NEW'", ClockConfig.utc(clock), cut(ref));
  }

  @Override
  @Transactional
  public void upsertLocalAccount(long login, long customerId, String typeCode, String group, int leverage, LocalDateTime openedAt) {
    LocalDateTime now = ClockConfig.utc(clock);
    jdbc.update("INSERT INTO mt_account (login, customer_id, account_type_code, group_name, leverage, balance, credit, status, opened_at, synced_at)"
        + " VALUES (?,?,?,?,?,0,0,'ACTIVE',?,?)"
        + " ON DUPLICATE KEY UPDATE customer_id=VALUES(customer_id), account_type_code=VALUES(account_type_code), group_name=VALUES(group_name),"
        + " leverage=VALUES(leverage), opened_at=COALESCE(opened_at, VALUES(opened_at)), synced_at=VALUES(synced_at)",
        login, customerId, typeCode, group, leverage, openedAt, now);
    // 第 5 批 B5-5：开户的账号第一段组变更段不设起点（T-13）；快照里原来是别的组（同步先建了档、之后被改）按改组写段
    segments.ensure(login, group);
    // AC-03-07：开户的组没配返佣 → 提醒（账号照常开）
    if (group != null && !group.isBlank() && !coverage.configured(group)) {
      alerts.raise(new MtAlerts.Alert(MtAlerts.Level.MEDIUM, "NORULE", "OPENGROUP:" + login, "开户的组没配返佣：" + group, "Account opened in a group without rebate rules: " + group,
          "新开账号 " + login + " 在组 " + group + "，返佣方案里没有这个组。账号已照常开；这个账号的成交会写 0.00「未配返佣」明细，请到返佣方案配好这个组。",
          "New account " + login + " is in group " + group + ", which no rebate plan covers. The account is open; its trades get 0.00 \"no rebate rule\" items until the group is configured."));
    }
  }

  @Override
  public List<Map<String, Object>> accountsOf(long customerId) {
    return jdbc.query("SELECT login, group_name, leverage, balance, credit, status, opened_at, account_type_code, missing_since FROM mt_account WHERE customer_id=? ORDER BY login",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("login", rs.getLong(1));
          m.put("typeCode", rs.getString(8));
          m.put("group", rs.getString(2));
          m.put("leverage", (Integer) rs.getObject(3));
          m.put("balance", rs.getBigDecimal(4));
          m.put("credit", rs.getBigDecimal(5));
          m.put("status", rs.getString(6));
          m.put("openedAt", rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toLocalDateTime());
          // crm-mt5-sync-guard#1：同步时在 MT5 找不到（有值）→ 门户、后台显示余额"未同步 / 取不到"
          m.put("missingSince", rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toLocalDateTime());
          return m;
        }, customerId);
  }

  // ------------------------------------------------------------------ 小工具

  static String categoryOf(String kind) {
    return switch (kind) {
      case "BALANCE", "CREDIT" -> "BALANCE";
      case "GROUP" -> "GROUP";
      case "LEVERAGE" -> "LEVERAGE";
      default -> "ACCOUNT";
    };
  }

  private static String fieldNameZh(String field) {
    return switch (field) {
      case "balance" -> "余额";
      case "credit" -> "信用";
      case "leverage" -> "杠杆";
      case "group" -> "组";
      default -> "登录号";
    };
  }

  private static String show(String v) {
    return v == null ? "（空）" : v;
  }

  private static String cut(String s) {
    if (s == null) return null;
    return s.length() > 190 ? s.substring(0, 190) : s;
  }

  private static String str(Object o) {
    return o == null ? null : String.valueOf(o);
  }

  private static String money(Object o) {
    return o == null ? null : ((BigDecimal) o).stripTrailingZeros().toPlainString();
  }

  private static Map<String, Object> row(String group, Object leverage, BigDecimal balance, BigDecimal credit) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("group_name", group);
    m.put("leverage", leverage);
    m.put("balance", balance);
    m.put("credit", credit);
    return m;
  }

  // ------------------------------------------------------------------ 查询（给后台页面）

  /** 概览：账号数、组 / 品种数、最近一次同步、未处理提醒（红 / 黄 / 超 24 小时） */
  public Map<String, Object> overview() {
    LocalDateTime now = ClockConfig.utc(clock);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("accounts", count("SELECT COUNT(*) FROM mt_account"));
    m.put("groups", count("SELECT COUNT(*) FROM mt_group"));
    m.put("symbols", count("SELECT COUNT(*) FROM mt_symbol"));
    m.put("openHigh", count("SELECT COUNT(*) FROM mt_alert WHERE status='OPEN' AND level='HIGH'"));
    m.put("openMedium", count("SELECT COUNT(*) FROM mt_alert WHERE status='OPEN' AND level='MEDIUM'"));
    m.put("overdue", count("SELECT COUNT(*) FROM mt_alert WHERE status='OPEN' AND created_at < ?", now.minusHours(ALERT_OVERDUE_HOURS)));
    m.put("lastSync", jdbc.query("SELECT id, trigger_kind, started_at, finished_at, accounts, changes_count, result, error FROM mt_sync_run ORDER BY id DESC LIMIT 1",
        rs -> {
          if (!rs.next()) return null;
          Map<String, Object> r = new LinkedHashMap<>();
          r.put("id", rs.getLong(1));
          r.put("trigger", rs.getString(2));
          r.put("startedAt", rs.getTimestamp(3).toLocalDateTime());
          r.put("finishedAt", rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toLocalDateTime());
          r.put("accounts", rs.getInt(5));
          r.put("changes", rs.getInt(6));
          r.put("result", rs.getString(7));
          r.put("error", rs.getString(8) == null ? "" : rs.getString(8));
          return r;
        }));
    return m;
  }

  private long count(String sql, Object... args) {
    Long n = jdbc.queryForObject(sql, Long.class, args);
    return n == null ? 0 : n;
  }

  /** 变更记录的游标列（按发现时间倒序，同一时刻按编号；arch/CursorColumnsTest 查库核对是 DATETIME(3)） */
  public static final Paging.CursorCols CHANGE_CURSOR = new Paging.CursorCols("mt_change", "c", "detected_at", "id");

  /** 变更记录筛选后的总条数（列表"共 N 条"） */
  public long countChanges(String source, String severity, Long login) {
    return countChanges(source, severity, login, null);
  }

  /** 同上，加发现时间段（B6-9f L10；range 为 null 不筛） */
  public long countChanges(String source, String severity, Long login, app.crm.common.web.DayRange range) {
    List<Object> args = new ArrayList<>();
    String where = changeFilter(source, severity, login, range, args);
    return count("SELECT COUNT(*) FROM mt_change c WHERE 1=1" + where, args.toArray());
  }

  private static String changeFilter(String source, String severity, Long login, app.crm.common.web.DayRange range, List<Object> args) {
    StringBuilder sql = new StringBuilder();
    if (range != null) {
      sql.append(range.sql("c.detected_at"));
      args.addAll(range.args());
    }
    if (source != null && !source.isBlank()) {
      sql.append(" AND c.source = ?");
      args.add(source.strip().toUpperCase());
    }
    if (severity != null && !severity.isBlank()) {
      sql.append(" AND c.severity = ?");
      args.add(severity.strip().toUpperCase());
    }
    if (login != null) {
      sql.append(" AND c.login = ?");
      args.add(login);
    }
    return sql.toString();
  }

  /** 变更记录的一页（按（发现时间, id）倒序，游标是 Paging 的"毫秒_编号"；以前按 id 接着取、回的游标第 2 页 400） */
  public List<Map<String, Object>> changes(String source, String severity, Long login, Paging page, int limit) {
    return changes(source, severity, login, null, page, limit);
  }

  /**
   * 同上，加发现时间段（第 6 批 B6-9f LB-2 / AC-35-06 L10；range 为 null 不筛）。EXPLAIN（测试库实测，近 30 天）：走 idx_mt_change_detected (detected_at, id)，range + Backward index scan，不 filesort。
   */
  public List<Map<String, Object>> changes(String source, String severity, Long login, app.crm.common.web.DayRange range, Paging page, int limit) {
    List<Object> args = new ArrayList<>();
    StringBuilder sql = new StringBuilder("SELECT c.id, c.kind, c.login, c.field, c.before_value, c.after_value, c.source, c.order_ref, c.severity, c.status,"
        + " c.detected_at, c.alert_id, s.name AS by_name FROM mt_change c LEFT JOIN staff s ON s.id = c.handled_by WHERE 1=1");
    sql.append(changeFilter(source, severity, login, range, args));
    sql.append(page.keyset(CHANGE_CURSOR, false, args));
    sql.append(" ORDER BY c.detected_at DESC, c.id DESC LIMIT ?");
    args.add(limit);
    return jdbc.query(sql.toString(), (rs, i) -> {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", rs.getLong("id"));
      m.put("kind", rs.getString("kind"));
      m.put("login", rs.getObject("login") == null ? null : rs.getLong("login"));
      m.put("field", rs.getString("field"));
      m.put("before", rs.getString("before_value"));
      m.put("after", rs.getString("after_value"));
      m.put("source", rs.getString("source"));
      m.put("orderRef", rs.getString("order_ref"));
      m.put("severity", rs.getString("severity"));
      m.put("status", rs.getString("status"));
      m.put("at", rs.getTimestamp("detected_at").toLocalDateTime());
      m.put("by", rs.getString("by_name"));
      return m;
    }, args.toArray());
  }
}
