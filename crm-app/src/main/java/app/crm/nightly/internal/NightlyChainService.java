package app.crm.nightly.internal;

import app.crm.restore.api.RestoreGate;
import app.crm.alert.api.AlertCategory;
import app.crm.alert.api.AlertRecipients;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.time.EffectiveTime;
import app.crm.common.time.ServerTime;
import app.crm.nightly.api.NightlyOps;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import app.crm.rebate.api.SettlementOps;
import app.crm.recon.api.ReconOps;
import app.crm.sales.api.PerfDailyOps;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 夜间任务链的实现（规矩见 {@link NightlyOps}；技术方案 7.2、13.9）。
 *
 * <p>锁：这一天的链的锁是 {@code nightly_day} 那一行的租约（lease_owner + lease_until_utc，照 rebate 的 {@code JobLease}：单条自动提交的条件更新、按数据库时钟判过期、
 * 放锁设成 1970 年）。每一步开始前续一次。步骤状态的读写都是单条自动提交的语句，拿着锁的那一轮才写；不加锁读、不进锁顺序层。
 * 第 ①、② 步调 {@link SettlementOps}（它自己的事务、锁照 B5-3），第 ④ 步调 {@link PerfDailyOps}；这里不包事务。
 */
@Service
class NightlyChainService implements NightlyOps {
  private static final Logger log = LoggerFactory.getLogger(NightlyChainService.class);
  /** 服务器 00:20 起做前一天（7.2 第 1 步；和 B5-3 日结的到点时刻一样） */
  static final LocalTime START_AT = LocalTime.of(0, 20);
  /** 服务器 01:00 前一天第 ④ 步还没完成 → 高级提醒（7.2"01:00 前做完"，S-Q12） */
  static final LocalTime DEADLINE = LocalTime.of(1, 0);
  /** 锁的时长：每一步开始前续一次；补拉、日结一步最长按 30 分钟算 */
  static final int LEASE_MINUTES = 30;
  /** 失败原因最多存多少个字 */
  static final int ERROR_MAX = 500;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final EffectiveTime effective;
  private final Clock clock;
  private final SettlementOps settlement;
  private final PerfDailyOps perf;
  private final app.crm.monitor.api.Monitor monitor;
  private final ReconOps recon;
  private final TemplateMailer mailer;
  private final AlertRecipients recipients;
  private final Audit audit;
  private final ObjectProvider<TaskScheduler> scheduler;
  private final ObjectProvider<StepHook> hooks;
  /** 第 7 批 B7-2：恢复数据待确认时夜间链不启动（日结会给佣金钱包入账，R-43-01） */
  private final RestoreGate restore;

  NightlyChainService(JdbcTemplate jdbc, PlatformTransactionManager txm, EffectiveTime effective, Clock clock, SettlementOps settlement, PerfDailyOps perf,
      app.crm.monitor.api.Monitor monitor, ReconOps recon, TemplateMailer mailer, AlertRecipients recipients, Audit audit, ObjectProvider<TaskScheduler> scheduler, ObjectProvider<StepHook> hooks,
      RestoreGate restore) {
    this.restore = restore;
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(txm);
    this.effective = effective;
    this.clock = clock;
    this.settlement = settlement;
    this.perf = perf;
    this.monitor = monitor;
    this.recon = recon;
    this.mailer = mailer;
    this.recipients = recipients;
    this.audit = audit;
    this.scheduler = scheduler;
    this.hooks = hooks;
  }

  // ------------------------------------------------------------------ 启动

  @Override
  public List<LocalDate> tick() {
    LocalDateTime wall = ServerTime.toWall(effective.mt5Now());
    LocalDate yesterday = wall.toLocalDate().minusDays(1);
    List<LocalDate> days = dueDays(wall, settlement.openDaysBefore(yesterday),
        jdbc.queryForList("SELECT DISTINCT server_day FROM nightly_run WHERE status IN (?, ?)", LocalDate.class, RUNNING, PENDING));
    List<LocalDate> touched = new ArrayList<>();
    for (LocalDate d : days) {
      try {
        if (runDay(d)) touched.add(d);
      } catch (RuntimeException e) {
        log.error("夜间任务链 {} 这一轮出错（下一分钟再来）：{}", d, e.toString(), e);
      }
    }
    overdue(yesterday, wall);
    return touched;
  }

  /**
   * 这一轮要推进哪几天（从早到晚）：服务器 00:20 起的前一天；更早、日闸还没关的天（停机、等算完，B5-3 不设回看窗口）；
   * 正在跑 / 重跑后等着跑的天。今天和以后的天不做（没过完）。
   */
  static List<LocalDate> dueDays(LocalDateTime wall, Collection<LocalDate> openOlder, Collection<LocalDate> inProgress) {
    LocalDate today = wall.toLocalDate();
    TreeSet<LocalDate> out = new TreeSet<>();
    if (!wall.toLocalTime().isBefore(START_AT)) out.add(today.minusDays(1));
    for (LocalDate d : openOlder) if (d.isBefore(today.minusDays(1))) out.add(d);
    for (LocalDate d : inProgress) if (d.isBefore(today)) out.add(d);
    return new ArrayList<>(out);
  }

  @Override
  public java.util.concurrent.Future<?> kick() {
    TaskScheduler s = scheduler.getIfAvailable();
    if (s == null) throw new IllegalStateException("没有调度器");
    // 交给调度线程跑（调度器的任务装饰把来源设成后台任务，调 MT5 带 X-Crm-Origin: job），不在请求线程上跑
    return s.schedule(() -> {
      try {
        tick();
      } catch (RuntimeException e) {
        log.error("夜间任务链（定时器拉起的这一轮）出错：{}", e.toString(), e);
      }
    }, Instant.now());
  }

  // ------------------------------------------------------------------ 推进一天

  @Override
  public boolean runDay(LocalDate day) {
    // B7-2：每分钟一轮、定时器 crm nightly、重跑后的 kick 都从这里推进一天——闸门放这一处（tick 的"超时没跑完"告警照常）
    if (restore.pending()) return false;
    String owner = UUID.randomUUID().toString();
    if (!acquire(day, owner)) return false;
    try {
      advance(day, owner);
    } finally {
      jdbc.update("UPDATE nightly_day SET lease_owner = NULL, lease_until_utc = '1970-01-01 00:00:01' WHERE server_day = ? AND lease_owner = ?", Date.valueOf(day), owner);
    }
    return true;
  }

  /** 拿这一天的锁：没有行先建（撞主键 = 别人建了），再一条条件更新——没人拿或已过期才拿得到 */
  private boolean acquire(LocalDate day, String owner) {
    jdbc.update("INSERT INTO nightly_day (server_day, started_utc) VALUES (?, ?) ON DUPLICATE KEY UPDATE server_day = server_day", Date.valueOf(day), now());
    return jdbc.update("UPDATE nightly_day SET lease_owner = ?, lease_until_utc = UTC_TIMESTAMP(3) + INTERVAL " + LEASE_MINUTES + " MINUTE"
        + " WHERE server_day = ? AND (lease_owner IS NULL OR lease_until_utc < UTC_TIMESTAMP(3))", owner, Date.valueOf(day)) == 1;
  }

  private boolean renew(LocalDate day, String owner) {
    return jdbc.update("UPDATE nightly_day SET lease_until_utc = UTC_TIMESTAMP(3) + INTERVAL " + LEASE_MINUTES + " MINUTE WHERE server_day = ? AND lease_owner = ?",
        Date.valueOf(day), owner) == 1;
  }

  /** 一步做完的结果：done = 完成（或跳过）、可以接着下一步；否则这一步在等前提，停在这里 */
  record Result(String status, String detail) {
    static Result done(String detail) {
      return new Result(DONE, detail);
    }

    static Result waiting(String detail) {
      return new Result(RUNNING, detail);
    }
  }

  private void advance(LocalDate day, String owner) {
    Map<Integer, String> st = statuses(day);
    for (int step = 1; step <= STEPS; step++) {
      String s = st.get(step);
      if (DONE.equals(s) || SKIPPED.equals(s)) continue;
      // 失败：停在这一步，等人修好后 rerun（不自动重试）
      if (FAILED.equals(s)) return;
      if (!renew(day, owner)) {
        log.warn("夜间任务链 {}：锁已经不是这一轮的了（过期被别人拿走），停", day);
        return;
      }
      if (!start(day, step, s)) return;
      StepHook hook = hooks.getIfAvailable();
      Result r;
      try {
        if (hook != null) hook.beforeStep(day, step);
        r = execute(day, step);
      } catch (RuntimeException e) {
        fail(day, step, e);
        return;
      }
      if (!RUNNING.equals(r.status())) {
        jdbc.update("UPDATE nightly_run SET status = ?, ended_utc = ?, detail = ?, error = NULL WHERE server_day = ? AND step = ? AND status = ?", r.status(), now(),
            clip(r.detail(), 200), Date.valueOf(day), step, RUNNING);
        continue;
      }
      // 等前提（时钟暂停、还有待算、拉成交的任务在跑、日结还有没结成的 IB）：后面的步骤不开始，下一分钟接着做这一步
      jdbc.update("UPDATE nightly_run SET detail = ? WHERE server_day = ? AND step = ? AND status = ?", clip(r.detail(), 200), Date.valueOf(day), step, RUNNING);
      return;
    }
  }

  /** 这一步开始（或接着做）：没有行就建一行"运行中"，有行就条件更新——只有"运行中（上一轮在等）/ 重跑后等着跑"能开始；改到 0 行说明状态变了，停 */
  private boolean start(LocalDate day, int step, String status) {
    LocalDateTime now = now();
    if (status == null) {
      try {
        jdbc.update("INSERT INTO nightly_run (server_day, step, status, attempt, started_utc) VALUES (?, ?, ?, 1, ?)", Date.valueOf(day), step, RUNNING, now);
        return true;
      } catch (DuplicateKeyException e) {
        return false;
      }
    }
    return jdbc.update("UPDATE nightly_run SET status = ?, attempt = attempt + 1, started_utc = COALESCE(started_utc, ?) WHERE server_day = ? AND step = ? AND status IN (?, ?)",
        RUNNING, now, Date.valueOf(day), step, RUNNING, PENDING) == 1;
  }

  private Result execute(LocalDate day, int step) {
    switch (step) {
      case 1: {
        SettlementOps.Run r = settlement.refill(day);
        return r.outcome() == SettlementOps.Outcome.DONE ? Result.done("整天补拉完成、D 日没有待算") : Result.waiting(waitText(r.outcome()));
      }
      case 2: {
        SettlementOps.Run r = settlement.closeAndSettle(day);
        return r.outcome() == SettlementOps.Outcome.DONE ? Result.done("新出日结单 " + r.settled() + " 张，迟到成交 " + r.late() + " 笔")
            : Result.waiting(waitText(r.outcome()));
      }
      case 3: {
        // B6-4 crm ↔ TopUP 入金先跑（查不通的客户不判、不抛，不挡链），B6-2 crm ↔ MT5 后跑（补拉完成标记对不上 / 比的时候出错 → 抛出，
        // 这一步失败、发高级提醒；重跑两个都再跑，差异只加次数）；B6-5 TopUP 出金付款状态在入金之后、MT5 之前（同样查不通不抛）
        ReconOps.Batch t = recon.runTopUpDeposits(day);
        ReconOps.Batch p = recon.runTopUpPayouts(day);
        ReconOps.Batch b = recon.runMt5(day);
        return Result.done("MT5：一致 " + b.matched() + "、差异 " + b.diffs() + "；TopUP 入金：覆盖 " + t.covered() + " / " + t.coverageTotal()
            + " 个客户、一致 " + t.matched() + "、差异 " + t.diffs() + "；TopUP 出金：覆盖 " + p.covered() + " / " + p.coverageTotal()
            + " 张、一致 " + p.matched() + "、差异 " + p.diffs());
      }
      case 4: {
        int rows = perf.runThrough(day);
        // B6-7：第 ④ 步做完报一次外部心跳（N14）。心跳失败只提醒、不挡链：Monitor.heartbeat 自己不抛，这里再兜一层
        String hb;
        try {
          hb = switch (monitor.heartbeat(day)) {
            case SENT -> "已报";
            case NOT_CONFIGURED -> "没配";
            case FAILED -> "失败（已提醒）";
          };
        } catch (RuntimeException e) {
          log.error("夜间任务链 {}：外部心跳出错，不挡链", day, e);
          hb = "出错（不挡链）";
        }
        return Result.done("业绩日快照更新 " + rows + " 行；外部心跳" + hb);
      }
      case 5: {
        // B6-7：钱包核对 + 佣金重算对比，只比不改；不一致发安全类高级提醒，同一服务器日每类一条（重跑不重复）
        app.crm.monitor.api.Monitor.Checks c = monitor.nightlyChecks(day);
        return Result.done("钱包 " + c.wallets() + " 个、不一致 " + c.walletMismatches() + " 处；佣金重算 " + c.recheckChecked() + " 条、不一致 "
            + c.recheckMismatches() + " 条、数据不全 " + c.recheckIncomplete() + " 条");
      }
      default:
        throw new IllegalArgumentException("没有第 " + step + " 步");
    }
  }

  static String waitText(SettlementOps.Outcome o) {
    switch (o) {
      case NOT_DUE:
        return "等：D 日还没过完";
      case PAUSED_CLOCK:
        return "等：时钟告警暂停算佣，恢复后自动接着做";
      case BUSY:
        return "等：拉成交的任务在跑";
      case WAITING_CALC:
        return "等：D 日还有待算的成交";
      case UNSETTLED:
        return "等：结完一遍还有待结算的明细（已发漏入账提醒），下一分钟重试";
      default:
        return "等：" + o;
    }
  }

  private void fail(LocalDate day, int step, RuntimeException e) {
    String why = clip(e.toString(), ERROR_MAX);
    log.error("夜间任务链 {} 第 {} 步（{}）失败，停在这一步：{}", day, step, STEP_NAMES.get(step - 1), e.toString(), e);
    jdbc.update("UPDATE nightly_run SET status = ?, ended_utc = ?, error = ?, detail = NULL WHERE server_day = ? AND step = ? AND status = ?", FAILED, now(), why,
        Date.valueOf(day), step, RUNNING);
    alert(day, "FAILED", step, "夜间任务链 " + day + " 第 " + step + " 步（" + STEP_NAMES.get(step - 1) + "）失败",
        "Nightly chain " + day + " step " + step + " failed",
        "后面的步骤没有开始。失败原因：" + why, "Later steps did not start. Reason: " + why);
  }

  /** 服务器 01:00 起前一天第 ④ 步还没完成 → 一封高级提醒（同一天只一封） */
  private void overdue(LocalDate yesterday, LocalDateTime wall) {
    if (wall.toLocalTime().isBefore(DEADLINE)) return;
    String s = statuses(yesterday).get(4);
    if (DONE.equals(s)) return;
    alert(yesterday, "OVERDUE", 4, "夜间任务链 " + yesterday + " 到服务器 01:00 还没做完", "Nightly chain " + yesterday + " not finished by 01:00 server time",
        "第 ④ 步（业绩日快照）还没完成，对账、业绩可能还没出。", "Step 4 (daily performance snapshot) is not done; reconciliation and performance may be missing.");
  }

  /** 先插去重行（服务器日、类型、第几步），插进去了才发；和发件箱同一事务，发不出去（事务回滚）下一轮再发 */
  private void alert(LocalDate day, String kind, int step, String whatZh, String whatEn, String detailZh, String detailEn) {
    try {
      tx.executeWithoutResult(s -> {
        try {
          jdbc.update("INSERT INTO nightly_alert (server_day, kind, step, created_at) VALUES (?, ?, ?, ?)", Date.valueOf(day), kind, step, now());
        } catch (DuplicateKeyException e) {
          return;
        }
        mailer.alertList(TemplateKey.NIGHTLY_ALERT, to(), MailVars.of().put("what", whatZh, whatEn).put("detail", detailZh, detailEn)
            .put("day", day.toString()).put("step", String.valueOf(step)));
      });
    } catch (RuntimeException e) {
      log.error("夜间任务链提醒没发出去（下一轮再发）：{} {} 第 {} 步：{}", day, kind, step, e.toString(), e);
    }
  }

  /** 13.7"运营 + Amos"（任务书 Q9 按默认 A）：提醒邮箱"MT5 异常"类 + {@code SECURITY_ALERT_EMAILS}；alertList 按小写去重 */
  private List<String> to() {
    List<String> out = new ArrayList<>(recipients.emailsOf(AlertCategory.MT5));
    out.addAll(mailer.securityAlertEmails());
    return out;
  }

  // ------------------------------------------------------------------ 看、重跑

  @Override
  public Status status(LocalDate day) {
    Map<Integer, StepState> rows = new HashMap<>();
    jdbc.query("SELECT step, status, attempt, started_utc, ended_utc, detail, error, operator FROM nightly_run WHERE server_day = ?", rs -> {
      int step = rs.getInt(1);
      rows.put(step, new StepState(step, STEP_NAMES.get(step - 1), rs.getString(2), rs.getInt(3), rs.getObject(4, LocalDateTime.class), rs.getObject(5, LocalDateTime.class),
          rs.getString(6), rs.getString(7), rs.getString(8)));
    }, Date.valueOf(day));
    List<StepState> steps = new ArrayList<>();
    for (int i = 1; i <= STEPS; i++) steps.add(rows.getOrDefault(i, new StepState(i, STEP_NAMES.get(i - 1), null, 0, null, null, null, null, null)));
    Integer running = jdbc.queryForObject("SELECT COUNT(*) FROM nightly_day WHERE server_day = ? AND lease_owner IS NOT NULL AND lease_until_utc >= UTC_TIMESTAMP(3)",
        Integer.class, Date.valueOf(day));
    return new Status(day, running != null && running > 0, steps);
  }

  @Override
  public Status rerun(LocalDate day, int fromStep, String actorName, Map<String, String> identity) {
    if (fromStep < 1 || fromStep > STEPS) throw new BizException(400, "NIGHTLY_BAD_STEP", "--from 只能是 1～" + STEPS, Map.of("max", STEPS));
    if (effective.mt5Now().isBefore(ServerTime.dayEndUtc(day))) throw new BizException(409, "NIGHTLY_NOT_DUE", day + " 还没过完，不能重跑");
    String owner = UUID.randomUUID().toString();
    if (!acquire(day, owner)) throw new BizException(409, "NIGHTLY_RUNNING", day + " 的链正在跑，等它这一轮做完再重跑（crm nightly status " + day + " 看）");
    try {
      Map<Integer, String> st = statuses(day);
      for (int i = 1; i < fromStep; i++) {
        String s = st.get(i);
        if (!DONE.equals(s) && !SKIPPED.equals(s)) {
          throw new BizException(409, "NIGHTLY_EARLIER_NOT_DONE", "第 " + i + " 步（" + STEP_NAMES.get(i - 1) + "）还没完成，要从它重跑：--from " + i, Map.of("step", i));
        }
      }
      Map<String, Object> before = new LinkedHashMap<>();
      for (int i = fromStep; i <= STEPS; i++) before.put(String.valueOf(i), st.get(i) == null ? "未开始" : st.get(i));
      tx.executeWithoutResult(s -> {
        jdbc.update("UPDATE nightly_run SET status = ?, started_utc = NULL, ended_utc = NULL, detail = ?, error = NULL, operator = ? WHERE server_day = ? AND step >= ?",
            PENDING, "重跑（--from " + fromStep + "）", clip(actorName, 128), Date.valueOf(day), fromStep);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("serverDay", day.toString());
        after.put("from", fromStep);
        audit.write(new Audit.Entry(new Audit.Actor(Audit.ActorType.SERVER_CMD, null, actorName), "系统", "nightly_run", day.toString(), "夜间任务链·重跑", before, after,
            identity, null, null, false));
      });
    } finally {
      jdbc.update("UPDATE nightly_day SET lease_owner = NULL, lease_until_utc = '1970-01-01 00:00:01' WHERE server_day = ? AND lease_owner = ?", Date.valueOf(day), owner);
    }
    return status(day);
  }

  // ------------------------------------------------------------------ 小工具

  private Map<Integer, String> statuses(LocalDate day) {
    Map<Integer, String> out = new HashMap<>();
    jdbc.query("SELECT step, status FROM nightly_run WHERE server_day = ?", rs -> {
      out.put(rs.getInt(1), rs.getString(2));
    }, Date.valueOf(day));
    return out;
  }

  private LocalDateTime now() {
    return ClockConfig.utc(clock);
  }

  static String clip(String s, int max) {
    if (s == null) return null;
    return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max - 1)) + "…";
  }
}
