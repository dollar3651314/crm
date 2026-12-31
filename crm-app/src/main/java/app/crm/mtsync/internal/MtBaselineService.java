package app.crm.mtsync.internal;

import app.crm.admin.api.AdminContext;
import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.approval.api.Reviewer;
import app.crm.common.audit.Audit;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.mtsync.api.MtAlerts;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 确认账号变少、以本轮为新基线（crm-sync-baseline#1，#226 审查 🟡1）。MT5 那边真的删了一半以上的账号后，账号同步按"少了一半"一直作废（{@link MtSyncService#anomaly}），
 * 这里给出口：
 * <ol>
 *   <li>超管在后台 MT5 › 同步记录发起，写原因（{@link #initiate}）：最近结束的一轮必须是"少了一半"作废的；建一张审批中心 {@code MT_BASELINE} 单。</li>
 *   <li>有 ZJ-08（调账审核，财务的审批权限）的同事在审批中心确认（{@link MtBaselineApprovalHandler}）。按项目地图第 92 条（Amos 12-23"管理员一个人就可以做所有事情"），
 *       超管也可以自己确认：审批中心放行、审计标"管理员单人完成"、{@code AdminAloneAlerts} 发高级提醒；不是超管的不能确认自己发起的（审批中心 SELF_INITIATED）。</li>
 *   <li>下一轮同步遇到"少了一半"照 MT5 实际数通过（{@code MtSyncService#useBaseline}），缺的账号保留 missing_since / "取不到"；那一轮没少一半就作废。</li>
 * </ol>
 * 每一步都写高危审计、发高级安全提醒（MONITOR_ALERT 发 SECURITY_ALERT_EMAILS）。同一时刻只有一条没结束的基线（唯一键 uk_mt_sync_baseline_open）。
 */
@Service
public class MtBaselineService {
  /** 审批类型（V69） */
  public static final String TYPE = "MT_BASELINE";
  /** 提醒种类（mt_alert.category） */
  public static final String ALERT = "SYNC_BASELINE";
  public static final int REASON_MAX = 500;
  static final String ADMIN_ALONE = "管理员单人完成（自己发起、自己确认）";

  private final JdbcTemplate jdbc;
  private final ApprovalCenter approvals;
  private final Audit audit;
  private final MtAlerts alerts;
  private final Clock clock;
  private final TransactionTemplate tx;

  public MtBaselineService(JdbcTemplate jdbc, ApprovalCenter approvals, Audit audit, MtAlerts alerts, Clock clock, PlatformTransactionManager txm) {
    this.jdbc = jdbc;
    this.approvals = approvals;
    this.audit = audit;
    this.alerts = alerts;
    this.clock = clock;
    this.tx = new TransactionTemplate(txm);
  }

  /** 最近结束的一轮同步：id、结果、失败原因、"少了一半"时的账号数；没有回 null */
  private Map<String, Object> lastFinished() {
    List<Map<String, Object>> l = jdbc.queryForList("SELECT id, result, error, half_pulled FROM mt_sync_run WHERE result <> 'RUNNING' ORDER BY id DESC LIMIT 1");
    return l.isEmpty() ? null : l.get(0);
  }

  /** 新基线账号数少于"少了一半"的判断门槛：确认后以后再少一半也不报 */
  static boolean lowBase(int pulled) {
    return pulled < MtSyncService.ANOMALY_MIN_LAST;
  }

  /** 摘要里的提示（中文摘要；同步记录页按 lowBase 出中英提示） */
  static final String LOW_BASE_NOTE = "，少于 " + MtSyncService.ANOMALY_MIN_LAST + " 个：确认后以后再少一半也不报";

  /** 是"少了一半"作废的那一轮（同步时记了 half_pulled；"一个账号都没给"的不记） */
  static boolean halfAnomaly(Map<String, Object> run) {
    return run != null && "FAILED".equals(run.get("result")) && run.get("half_pulled") != null;
  }

  /** 同步记录页上的那一块：能不能发起（最近一轮是"少了一半"作废、没有没结束的基线）、最近一条基线 */
  public Map<String, Object> view() {
    Map<String, Object> out = new LinkedHashMap<>();
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT b.id, b.status, b.reason, b.failed_error, b.initiated_by, s.name initiator, b.initiated_at, b.approval_no,"
        + " b.confirmed_by, c.name confirmer, b.confirmed_at, b.finished_at, b.used_run_id, b.pulled FROM mt_sync_baseline b LEFT JOIN staff s ON s.id = b.initiated_by"
        + " LEFT JOIN staff c ON c.id = b.confirmed_by ORDER BY b.id DESC LIMIT 1");
    Map<String, Object> latest = null;
    if (!rows.isEmpty()) {
      Map<String, Object> r = rows.get(0);
      latest = new LinkedHashMap<>();
      latest.put("id", r.get("id"));
      latest.put("status", r.get("status"));
      latest.put("reason", r.get("reason") instanceof String s ? app.crm.common.text.WalletMask.mask(s) : r.get("reason"));
      latest.put("failedError", r.get("failed_error"));
      latest.put("initiator", r.get("initiator"));
      latest.put("initiatedAt", r.get("initiated_at"));
      latest.put("approvalNo", r.get("approval_no"));
      latest.put("confirmer", r.get("confirmer"));
      latest.put("confirmedAt", r.get("confirmed_at"));
      latest.put("finishedAt", r.get("finished_at"));
      latest.put("usedRun", r.get("used_run_id"));
      int pulled = ((Number) r.get("pulled")).intValue();
      latest.put("pulled", pulled);
      latest.put("lowBase", lowBase(pulled));
    }
    boolean open = latest != null && ("PENDING".equals(latest.get("status")) || "CONFIRMED".equals(latest.get("status")));
    out.put("canInitiate", !open && halfAnomaly(lastFinished()));
    out.put("latest", latest);
    return out;
  }

  /** 超管发起：写原因；最近结束的一轮必须是"少了一半"作废的；已有没结束的基线 409。返回基线 id 和审批单号 */
  public Map<String, Object> initiate(AdminContext ctx, String reasonIn) {
    if (!ctx.superAdmin()) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "风控", null, null, "越权访问", null, null,
          Map.of("api", "POST /api/admin/mt/sync-baseline", "perm", "超管"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限：以本轮为新基线只能由超管发起");
    }
    String reason = reasonIn == null ? "" : reasonIn.strip();
    if (reason.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请写原因");
    if (reason.codePointCount(0, reason.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + REASON_MAX + " 个字");
    Map<String, Object> run = lastFinished();
    if (!halfAnomaly(run)) {
      throw new BizException(409, "BASELINE_NOT_NEEDED", "最近一轮同步不是因为\"账号比上次少了一半以上\"作废的，不用以本轮为新基线");
    }
    long runId = ((Number) run.get("id")).longValue();
    String error = (String) run.get("error");
    int pulled = ((Number) run.get("half_pulled")).intValue();
    String no = approvals.allocateNo();
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    try {
      return tx.execute(st -> {
        LocalDateTime now = ClockConfig.utc(clock);
        jdbc.update("INSERT INTO mt_sync_baseline (status, open_flag, reason, failed_run_id, failed_error, pulled, initiated_by, initiated_at, approval_no)"
            + " VALUES ('PENDING',1,?,?,?,?,?,?,?)", reason, runId, error, pulled, ctx.staffId(), now, no);
        long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        // crm-a-batch#3（#234 审查 🟡2 / 遗留 ⑤）：新基线不到 {@link MtSyncService#ANOMALY_MIN_LAST} 个账号时，以后再少一半也不报——审批中心详情的摘要里写明，确认的人看得到
        String summary = "以同步 #" + runId + "（" + pulled + " 个账号" + (lowBase(pulled) ? LOW_BASE_NOTE : "") + "）为新基线 · " + reason;
        if (summary.codePointCount(0, summary.length()) > 200) summary = summary.substring(0, summary.offsetByCodePoints(0, 200));
        approvals.createWithNo(no, TYPE, String.valueOf(id), summary, "{\"baselineId\":" + id + ",\"run\":" + runId + "}", Approval.BY_STAFF, ctx.staffId(),
            ctx.name(), actor, ctx.ip());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", "PENDING");
        after.put("syncRun", runId);
        after.put("pulled", pulled);
        after.put("approvalNo", no);
        audit.write(new Audit.Entry(actor, "风控", "mt_sync_baseline", String.valueOf(id), "发起以本轮为新基线", Map.of(), after, Map.of("failedError", error),
            ctx.ip(), reason, true));
        alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT, ALERT + ":NEW:" + id, "有人发起 MT5 同步以本轮为新基线",
            "New baseline requested for MT5 sync",
            ctx.name() + "（员工号 " + ctx.staffId() + "）发起\"确认账号变少、以本轮为新基线\"（审批单 " + no + "），原因：" + reason + "。作废的那一轮：" + error
                + "。有 ZJ-08 的同事在审批中心确认后，下一轮同步照 MT5 实际账号数通过；不是你们安排的请马上在审批中心驳回。",
            "Staff " + ctx.staffId() + " requested a new baseline for MT5 sync (approval " + no + "). Once confirmed in the approval center, the next sync"
                + " passes with the actual MT5 account count. If this was not planned, reject it in the approval center now."),
            java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("approvalNo", no);
        out.put("status", "PENDING");
        return out;
      });
    } catch (DuplicateKeyException e) {
      throw new BizException(409, "BASELINE_OPEN", "已经有一条以本轮为新基线在等确认或等下一轮同步");
    }
  }

  /** 审批通过（审批事务里）：等确认 → 已确认；条件更新，改不到抛 409（整个审批事务回滚） */
  void confirmed(long id, Reviewer by, String approvalNo, boolean alone) {
    LocalDateTime now = ClockConfig.utc(clock);
    // #234 审查 🔴2 a：确认的必须还是发起时那件事——发起那一轮之后没成功同步过，最近结束的一轮仍是"少了一半"、账号数和发起时一样；
    // 不是就 409（审批事务回滚，单子还在，请驳回后重新发起）。普通读：同步表不在审批的锁序里，读到的只用来拒
    List<Map<String, Object>> b = jdbc.queryForList("SELECT failed_run_id, pulled FROM mt_sync_baseline WHERE id=?", id);
    if (b.isEmpty()) throw new BizException(409, "STATE_CHANGED", "这条新基线已经不在了");
    long failedRun = ((Number) b.get(0).get("failed_run_id")).longValue();
    int pulled = ((Number) b.get(0).get("pulled")).intValue();
    long okAfter = jdbc.queryForObject("SELECT COUNT(*) FROM mt_sync_run WHERE id > ? AND result = 'OK'", Long.class, failedRun);
    Map<String, Object> last = lastFinished();
    if (okAfter > 0 || !halfAnomaly(last) || ((Number) last.get("half_pulled")).intValue() != pulled) {
      throw new BizException(409, "BASELINE_STALE", "发起这张单以后同步情况变了（同步成功过，或最近一轮不是同样的账号变少），不能确认；请驳回，需要时重新发起");
    }
    if (jdbc.update("UPDATE mt_sync_baseline SET status='CONFIRMED', confirmed_by=?, confirmed_at=? WHERE id=? AND status='PENDING'", by.staffId(), now, id) != 1) {
      throw new BizException(409, "STATE_CHANGED", "这条新基线已经不是等确认的状态");
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("status", "CONFIRMED");
    after.put("approvalNo", approvalNo);
    // 项目地图第 92 条：超管自己发起、自己确认，和审批中心一样标"管理员单人完成"（高级提醒由 AdminAloneAlerts 发）
    if (alone) after.put(ApprovalCenter.ADMIN_ALONE_KEY, ADMIN_ALONE);
    audit.write(new Audit.Entry(Audit.Actor.staff(by.staffId(), by.name()), "风控", "mt_sync_baseline", String.valueOf(id), "确认以本轮为新基线",
        Map.of("status", "PENDING"), after, Map.of(), by.ip(), null, true));
    alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT, ALERT + ":OK:" + id, "MT5 同步新基线已确认", "MT5 sync new baseline confirmed",
        by.name() + "（员工号 " + by.staffId() + "）在审批中心确认了\"以本轮为新基线\"（审批单 " + approvalNo + "）。下一轮同步遇到\"账号比上次少了一半以上\"会照 MT5 实际数通过，"
            + "缺的账号保留\"取不到\"。",
        "Staff " + by.staffId() + " confirmed the new baseline for MT5 sync (approval " + approvalNo + "). The next sync passes with the actual MT5 account count;"
            + " missing accounts stay \"not synced\"."),
        java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
  }

  /** 驳回 / 撤回（审批事务里）：等确认 → REJECTED / WITHDRAWN，腾出"没结束的只许一条" */
  void closed(long id, String status, Audit.Actor by, String ip, String reason) {
    LocalDateTime now = ClockConfig.utc(clock);
    if (jdbc.update("UPDATE mt_sync_baseline SET status=?, open_flag=NULL, finished_at=? WHERE id=? AND status='PENDING'", status, now, id) == 1) {
      boolean withdrawn = "WITHDRAWN".equals(status);
      audit.write(new Audit.Entry(by, "风控", "mt_sync_baseline", String.valueOf(id), withdrawn ? "撤回以本轮为新基线" : "驳回以本轮为新基线",
          Map.of("status", "PENDING"), Map.of("status", status), Map.of(), ip, reason, true));
      // crm-a-batch#3（#234 审查 🟡4 / 遗留 ⑥）：驳回、撤回和发起 / 确认 / 作废 / 取消一样发高级提醒（安全提醒收件人收得到）
      String who = by.id() == null ? by.name() : by.name() + "（员工号 " + by.id() + "）";
      alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT, ALERT + (withdrawn ? ":WITHDRAWN:" : ":REJECTED:") + id,
          withdrawn ? "MT5 同步新基线被撤回" : "MT5 同步新基线被驳回", withdrawn ? "MT5 sync new baseline withdrawn" : "MT5 sync new baseline rejected",
          who + (withdrawn ? "撤回" : "驳回") + "了\"以本轮为新基线\"（第 " + id + " 条）" + (reason == null ? "" : "，原因：" + reason)
              + "。以后同步照旧按\"少了一半\"作废；需要时请超管重新发起。",
          "The new baseline (#" + id + ") for MT5 sync was " + (withdrawn ? "withdrawn" : "rejected") + ". Syncs are discarded again on a large drop;"
              + " a super admin can request a new one."),
          java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
    }
  }

  /**
   * 作废没结束的基线（等确认、已确认），返回作废了几条。{@code pulledNot} 为空：全部作废（同步成功，和同步同一个事务）；
   * 不为空：只作废账号数不等于它的（这一轮又是"少了一半"、但账号数和基线不一样，#234 复审 🔴1 a；同步事务已回滚，在 {@code afterAnomaly} 的事务里）。
   * 条件更新按 {@code status IN ('PENDING','CONFIRMED')}，不依赖先读出来的状态（#234 复审 🟡2：同时有人确认时不漏）。每条写高危审计、发高级提醒；
   * 等确认的那张审批单在事务提交后由 {@link #closeStaleApprovals} 系统撤回（🟡1）
   */
  int expire(Integer pulledNot, String note) {
    LocalDateTime now = ClockConfig.utc(clock);
    List<Map<String, Object>> rows = pulledNot == null
        ? jdbc.queryForList("SELECT id, status, pulled FROM mt_sync_baseline WHERE status IN ('PENDING','CONFIRMED')")
        : jdbc.queryForList("SELECT id, status, pulled FROM mt_sync_baseline WHERE status IN ('PENDING','CONFIRMED') AND pulled <> ?", pulledNot);
    int n = 0;
    for (Map<String, Object> r : rows) {
      long id = ((Number) r.get("id")).longValue();
      int changed = pulledNot == null
          ? jdbc.update("UPDATE mt_sync_baseline SET status='EXPIRED', open_flag=NULL, finished_at=? WHERE id=? AND status IN ('PENDING','CONFIRMED')", now, id)
          : jdbc.update("UPDATE mt_sync_baseline SET status='EXPIRED', open_flag=NULL, finished_at=? WHERE id=? AND status IN ('PENDING','CONFIRMED') AND pulled <> ?",
              now, id, pulledNot);
      if (changed != 1) continue;
      n++;
      audit.write(new Audit.Entry(Audit.Actor.system(), "风控", "mt_sync_baseline", String.valueOf(id), "新基线作废", Map.of("status", r.get("status")),
          Map.of("status", "EXPIRED"), Map.of("expireNote", note), null, null, true));
      alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT, ALERT + ":EXPIRED:" + id, "MT5 同步新基线已作废", "MT5 sync new baseline expired",
          "\"以本轮为新基线\"（第 " + id + " 条，发起时 " + r.get("pulled") + " 个账号）已作废：" + note + "。等确认的审批单由系统撤回；需要时请超管重新发起。",
          "The new baseline (#" + id + ", " + r.get("pulled") + " accounts when requested) expired. A pending approval is withdrawn by the system;"
              + " a super admin can request a new one if needed."),
          java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
    }
    return n;
  }

  /**
   * 超管取消一条没结束的基线（等确认或已确认，#234 复审 🔴1 b）：写原因，记高危审计、发高级提醒；等确认的审批单随后由系统撤回。
   * 不是超管 403 + 越权访问；不是没结束的 409 BASELINE_NOT_OPEN
   */
  public Map<String, Object> cancel(AdminContext ctx, long id, String reasonIn) {
    if (!ctx.superAdmin()) {
      audit.writeAlone(new Audit.Entry(Audit.Actor.staff(ctx.staffId(), ctx.name()), "风控", "mt_sync_baseline", String.valueOf(id), "越权访问", null, null,
          Map.of("api", "POST /api/admin/mt/sync-baseline/{id}/cancel", "perm", "超管"), ctx.ip(), null, false));
      throw new BizException(403, "FORBIDDEN", "没有权限：取消新基线只能由超管操作");
    }
    String reason = reasonIn == null ? "" : reasonIn.strip();
    if (reason.isEmpty()) throw new BizException(400, "REASON_REQUIRED", "请写原因");
    if (reason.codePointCount(0, reason.length()) > REASON_MAX) throw new BizException(400, "REASON_TOO_LONG", "原因最多 " + REASON_MAX + " 个字");
    Audit.Actor actor = Audit.Actor.staff(ctx.staffId(), ctx.name());
    tx.executeWithoutResult(st -> {
      List<String> was = jdbc.queryForList("SELECT status FROM mt_sync_baseline WHERE id=? AND status IN ('PENDING','CONFIRMED')", String.class, id);
      LocalDateTime now = ClockConfig.utc(clock);
      if (was.isEmpty() || jdbc.update("UPDATE mt_sync_baseline SET status='CANCELLED', open_flag=NULL, finished_at=? WHERE id=? AND status IN ('PENDING','CONFIRMED')",
          now, id) != 1) {
        throw new BizException(409, "BASELINE_NOT_OPEN", "这条新基线已经结束（用掉、作废、驳回、撤回或取消），不用再取消");
      }
      audit.write(new Audit.Entry(actor, "风控", "mt_sync_baseline", String.valueOf(id), "取消新基线", Map.of("status", was.get(0)), Map.of("status", "CANCELLED"),
          Map.of(), ctx.ip(), reason, true));
      alerts.raiseMonitor(new MtAlerts.Alert(MtAlerts.Level.HIGH, ALERT, ALERT + ":CANCELLED:" + id, "MT5 同步新基线被取消", "MT5 sync new baseline cancelled",
          ctx.name() + "（员工号 " + ctx.staffId() + "）取消了\"以本轮为新基线\"（第 " + id + " 条），原因：" + reason + "。以后同步照旧按\"少了一半\"作废；需要时请重新发起。",
          "Staff " + ctx.staffId() + " cancelled the new baseline (#" + id + ") for MT5 sync. Syncs are discarded again on a large drop; request a new one if needed."),
          java.util.Set.of(app.crm.alert.api.AlertCategory.MT5), true, null);
    });
    closeStaleApprovals();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("id", id);
    out.put("status", "CANCELLED");
    return out;
  }

  /**
   * 作废 / 取消了的基线，审批中心那张单还开着的，由系统撤回（#234 复审 🟡1，原第 9 节第 ⑦ 条），不留成待办。
   * 在事务外调：先在事务外定位（规则 15），每张单一个事务；撤回过或单子已经结束的记 {@code approval_closed_at}，下次不再找。出错只记日志，下一轮再试
   */
  public void closeStaleApprovals() {
    List<Map<String, Object>> rows;
    try {
      rows = jdbc.queryForList("SELECT id FROM mt_sync_baseline WHERE status IN ('EXPIRED','CANCELLED') AND approval_closed_at IS NULL ORDER BY id");
    } catch (RuntimeException e) {
      // 同步调它时不能因为这里出错把已成功的一轮记成失败
      org.slf4j.LoggerFactory.getLogger(MtBaselineService.class).warn("找要系统撤回的新基线审批单失败：{}", e.toString());
      return;
    }
    for (Map<String, Object> r : rows) {
      long id = ((Number) r.get("id")).longValue();
      try {
        ApprovalCenter.Located l = approvals.locateOpenByRef(TYPE, String.valueOf(id));
        tx.executeWithoutResult(st -> {
          if (l != null) approvals.withdrawBySystem(l, "这条新基线已作废或取消，审批单由系统撤回");
          jdbc.update("UPDATE mt_sync_baseline SET approval_closed_at=? WHERE id=? AND approval_closed_at IS NULL", ClockConfig.utc(clock), id);
        });
      } catch (RuntimeException e) {
        org.slf4j.LoggerFactory.getLogger(MtBaselineService.class).warn("新基线 {} 的审批单系统撤回失败：{}", id, e.toString());
      }
    }
  }
}
