package app.crm.approval.internal;

import app.crm.approval.api.Approval;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 审批中心的表（V4）：approval_type、approval、approval_step、approval_suspend。时间都是 UTC。
 * 加锁只在这几处：审批单 {@link #lockForUpdate}、一批人手上的单 {@link #claimedByForUpdate}（按单号排）、挂起原因 {@link #activeSuspendsForUpdate}；
 * 改状态的 UPDATE 都带条件（状态、领取人），对不上返回 false，调用方回 409。全局锁顺序见 {@code ApprovalCenter}。
 */
@Repository
public class ApprovalRepo {
  /** 一种类型的配置 */
  public record TypeRow(String type, String nameZh, String nameEn, String reviewPerm, int deadlineMinutes, boolean testOnly, boolean enabled) {}

  /** 一条挂起原因 */
  public record Suspend(long id, long approvalId, String code, String reason, LocalDateTime addedAt, String addedBy, LocalDateTime removedAt, String removedBy) {}

  /** 一条审批步骤 */
  public record Step(long staffId, String staffName, String result, String reason, LocalDateTime at) {}

  /** 审批记录（审计里这张单的条目） */
  public record History(LocalDateTime at, String actorType, String actorName, String action, String reason, String afterJson) {}

  private static final String COLS = "a.id, a.approval_no, a.type, a.ref_id, a.summary, a.payload_json, a.initiator_type, a.initiator_id, a.initiator_name,"
      + " a.status, a.claimed_by, a.claimed_by_name, a.claimed_at, a.deadline_at_utc, a.created_at, a.finished_at, a.finished_by, a.result_reason";

  /** {@link #lockForUpdate(String, String)} 的那一句（用例直接 EXPLAIN 它） */
  static final String LOCK_BY_REF_SQL = "SELECT " + COLS + " FROM approval a FORCE INDEX (idx_approval_type_ref) WHERE a.type = ? AND a.ref_id = ?"
      + " ORDER BY a.id LIMIT 1 FOR UPDATE OF a";

  private final JdbcTemplate jdbc;

  public ApprovalRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private static Long longOrNull(ResultSet rs, String col) throws SQLException {
    long v = rs.getLong(col);
    return rs.wasNull() ? null : v;
  }

  static Approval row(ResultSet rs, int i) throws SQLException {
    return new Approval(rs.getLong("id"), rs.getString("approval_no"), rs.getString("type"), rs.getString("ref_id"), rs.getString("summary"),
        rs.getString("payload_json"), rs.getString("initiator_type"), longOrNull(rs, "initiator_id"), rs.getString("initiator_name"),
        rs.getString("status"), longOrNull(rs, "claimed_by"), rs.getString("claimed_by_name"), rs.getObject("claimed_at", LocalDateTime.class),
        rs.getObject("deadline_at_utc", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class),
        rs.getObject("finished_at", LocalDateTime.class), longOrNull(rs, "finished_by"), rs.getString("result_reason"));
  }

  private static TypeRow typeRow(ResultSet rs, int i) throws SQLException {
    return new TypeRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getBoolean(6), rs.getBoolean(7));
  }

  public List<TypeRow> types() {
    return jdbc.query("SELECT type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled FROM approval_type ORDER BY type", ApprovalRepo::typeRow);
  }

  public TypeRow type(String type) {
    List<TypeRow> l = jdbc.query("SELECT type, name_zh, name_en, review_perm, deadline_minutes, test_only, enabled FROM approval_type WHERE type = ?",
        ApprovalRepo::typeRow, type);
    return l.isEmpty() ? null : l.get(0);
  }

  public long insert(String no, String type, String refId, String summary, String payloadJson, String initiatorType, Long initiatorId,
      String initiatorName, LocalDateTime deadline, LocalDateTime now) {
    GeneratedKeyHolder kh = new GeneratedKeyHolder();
    jdbc.update(c -> {
      var ps = c.prepareStatement("INSERT INTO approval (approval_no, type, ref_id, summary, payload_json, initiator_type, initiator_id, initiator_name, status,"
          + " deadline_at_utc, created_at) VALUES (?,?,?,?,?,?,?,?, 'PENDING', ?, ?)", java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setString(1, no);
      ps.setString(2, type);
      ps.setString(3, refId);
      ps.setString(4, summary);
      ps.setString(5, payloadJson);
      ps.setString(6, initiatorType);
      ps.setObject(7, initiatorId);
      ps.setString(8, initiatorName);
      ps.setObject(9, deadline);
      ps.setObject(10, now);
      return ps;
    }, kh);
    return kh.getKey().longValue();
  }

  /** 业务单在审时改了审批单 payload 里记的东西（IB 申请审核人改所选上级，#183 审查 🟡5）：只改还没结束的；返回改了没有 */
  public boolean setPayload(String no, String type, String payloadJson) {
    return jdbc.update("UPDATE approval SET payload_json = ? WHERE approval_no = ? AND type = ? AND status IN ('PENDING', 'CLAIMED')", payloadJson, no, type) == 1;
  }

  /** 不加锁看一眼（找类型、关联对象，好先锁业务单；锁上后再按 {@link #lockForUpdate} 读到的为准） */
  public Approval peek(long id) {
    List<Approval> l = jdbc.query("SELECT " + COLS + " FROM approval a WHERE a.id = ?", ApprovalRepo::row, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 按类型 + 关联对象找审批单号（门户撤回用；同一个关联对象只建过一张）；没有返回 null */
  public Long idByRef(String type, String refId) {
    List<Long> l = jdbc.queryForList("SELECT id FROM approval WHERE type = ? AND ref_id = ? ORDER BY id DESC LIMIT 1", Long.class, type, refId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 加锁读审批单（只锁这一行） */
  public Approval lockForUpdate(long id) {
    List<Approval> l = jdbc.query("SELECT " + COLS + " FROM approval a WHERE a.id = ? FOR UPDATE OF a", ApprovalRepo::row, id);
    return l.isEmpty() ? null : l.get(0);
  }

  /**
   * 按类型 + 关联对象加锁读审批单（B4-6：出金挂起只知道出金单号；LockOrder 仍认“审批单”）。
   * 指定走 idx_approval_type_ref（V64，#183 审查 🟡4）：只锁这一张；以前走 PRIMARY 全索引扫描，把扫过的别的审批单也锁上。
   */
  public Approval lockForUpdate(String type, String refId) {
    List<Approval> l = jdbc.query(LOCK_BY_REF_SQL, ApprovalRepo::row, type, refId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 领取：只有待领取的领得到 */
  public boolean claim(long id, long staffId, String name, LocalDateTime now) {
    return jdbc.update("UPDATE approval SET status = 'CLAIMED', claimed_by = ?, claimed_by_name = ?, claimed_at = ? WHERE id = ? AND status = 'PENDING'",
        staffId, name, now, id) == 1;
  }

  /** 释放：审核中 → 待领取（领取人是这个人才放） */
  public boolean release(long id, long claimedBy) {
    return jdbc.update("UPDATE approval SET status = 'PENDING', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL"
        + " WHERE id = ? AND status = 'CLAIMED' AND claimed_by = ?", id, claimedBy) == 1;
  }

  /** 定时释放：领取时刻 ≤ cutoff（= 现在 − 30 分钟）的才放（条件更新，和"通过"同时发生时只有一边做成） */
  public boolean releaseIfExpired(long id, LocalDateTime cutoff) {
    return jdbc.update("UPDATE approval SET status = 'PENDING', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL"
        + " WHERE id = ? AND status = 'CLAIMED' AND claimed_at <= ?", id, cutoff) == 1;
  }

  /** 定时任务要看的单：领取已满 30 分钟的（不加锁，逐张再用 {@link #releaseIfExpired} 条件更新） */
  public List<Long> expiredClaims(LocalDateTime cutoff, int limit) {
    return jdbc.queryForList("SELECT id FROM approval WHERE status = 'CLAIMED' AND claimed_at <= ? ORDER BY id LIMIT ?", Long.class, cutoff, limit);
  }

  /** 已通过 / 已驳回：只有本人领着的审核中的单才改得了 */
  public boolean finish(long id, String result, long staffId, String reason, LocalDateTime now) {
    return jdbc.update("UPDATE approval SET status = ?, finished_at = ?, finished_by = ?, result_reason = ? WHERE id = ? AND status = 'CLAIMED' AND claimed_by = ?",
        result, now, staffId, reason, id, staffId) == 1;
  }

  /** 撤回：状态还是 from 才改 */
  public boolean withdraw(long id, String from, LocalDateTime now) {
    return jdbc.update("UPDATE approval SET status = 'WITHDRAWN', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL, finished_at = ?"
        + " WHERE id = ? AND status = ?", now, id, from) == 1;
  }

  public void insertStep(long approvalId, long staffId, String staffName, String result, String reason, LocalDateTime now) {
    jdbc.update("INSERT INTO approval_step (approval_id, staff_id, staff_name, result, reason, at_utc) VALUES (?,?,?,?,?,?)", approvalId, staffId, staffName,
        result, reason, now);
  }

  public List<Step> steps(long approvalId) {
    return jdbc.query("SELECT staff_id, staff_name, result, reason, at_utc FROM approval_step WHERE approval_id = ? ORDER BY id",
        (rs, i) -> new Step(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, LocalDateTime.class)), approvalId);
  }

  /**
   * 这些人手上的审核中的单，一条加锁读按单号从小到大锁住（禁用员工、改角色、改角色权限点时释放用；调用方已锁住他们的员工行：员工行 → 审批单）。
   * 一次锁多张审批单的路径一律按单号排（和批量领取同一顺序）；以前编辑角色按员工号逐个锁，员工号小的人拿着单号大的单时和批量领取顺序相反、死锁
   * （PR #17 测试审查 🟡1，锁顺序不一致第 3 次；{@code LockingReadTest} 检查锁审批单的多行加锁读都 ORDER BY a.id）
   */
  public List<Approval> claimedByForUpdate(Collection<Long> staffIds) {
    if (staffIds.isEmpty()) return List.of();
    String marks = String.join(",", Collections.nCopies(staffIds.size(), "?"));
    return jdbc.query(CLAIMED_BY_SQL + marks + CLAIMED_BY_END, ApprovalRepo::row, staffIds.toArray());
  }

  /** 按领取人锁审核中的单：钉死 idx_approval_claimed（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String CLAIMED_BY_SQL = "SELECT " + COLS + " FROM approval a FORCE INDEX (idx_approval_claimed) WHERE a.claimed_by IN (";
  static final String CLAIMED_BY_END = ") AND a.status = 'CLAIMED' ORDER BY a.id FOR UPDATE OF a";

  // ---------------------------------------------------------------- 挂起

  public long insertSuspend(long approvalId, String reason, String by, LocalDateTime now) {
    return insertSuspend(approvalId, reason, null, by, now);
  }

  /** 带原因代码（B4-6：RISK / REVERSAL / DEBT；员工手工挂起 code 为 null）。 */
  public long insertSuspend(long approvalId, String reason, String code, String by, LocalDateTime now) {
    GeneratedKeyHolder kh = new GeneratedKeyHolder();
    jdbc.update(c -> {
      var ps = c.prepareStatement("INSERT INTO approval_suspend (approval_id, reason, code, added_at_utc, added_by) VALUES (?,?,?,?,?)",
          java.sql.Statement.RETURN_GENERATED_KEYS);
      ps.setLong(1, approvalId);
      ps.setString(2, reason);
      ps.setString(3, code);
      ps.setObject(4, now);
      ps.setString(5, by);
      return ps;
    }, kh);
    return kh.getKey().longValue();
  }

  private static Suspend suspend(ResultSet rs, int i) throws SQLException {
    return new Suspend(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getObject(5, LocalDateTime.class), rs.getString(6),
        rs.getObject(7, LocalDateTime.class), rs.getString(8));
  }

  /** 还挂着的原因，加锁（调用方已锁住审批单：审批单 → 挂起原因） */
  public List<Suspend> activeSuspendsForUpdate(long approvalId) {
    return jdbc.query(ACTIVE_SUSPENDS_SQL, ApprovalRepo::suspend, approvalId);
  }

  /** 还挂着的原因：钉死 idx_approval_suspend（crm-lock-index-check#1：表上有两个以上能用的二级索引，不指定时优化器随统计信息换索引，并发的两个事务锁的顺序不同会死锁，同 #223；scripts/check-lock-index.mjs 检查） */
  static final String ACTIVE_SUSPENDS_SQL = "SELECT s.id, s.approval_id, COALESCE(s.code, CASE WHEN s.reason LIKE '限制出金：%' THEN 'RISK' END), s.reason, s.added_at_utc,"
      + " s.added_by, s.removed_at_utc, s.removed_by FROM approval_suspend s FORCE INDEX (idx_approval_suspend)"
      + " WHERE s.approval_id = ? AND s.removed_at_utc IS NULL ORDER BY s.id FOR UPDATE OF s";

  public List<Suspend> activeSuspends(long approvalId) {
    return jdbc.query("SELECT id, approval_id, COALESCE(code, CASE WHEN reason LIKE '限制出金：%' THEN 'RISK' END), reason, added_at_utc, added_by, removed_at_utc, removed_by FROM approval_suspend"
        + " WHERE approval_id = ? AND removed_at_utc IS NULL ORDER BY id", ApprovalRepo::suspend, approvalId);
  }

  /** B4-6：一张出金单审批阶段还挂着的代码（不带员工手工挂起的 null）。 */
  public List<String> activeCodes(String type, String refId) {
    return jdbc.queryForList("SELECT COALESCE(s.code, CASE WHEN s.reason LIKE '限制出金：%' THEN 'RISK' END) FROM approval_suspend s JOIN approval a ON a.id=s.approval_id"
        + " WHERE a.type=? AND a.ref_id=? AND s.removed_at_utc IS NULL AND s.code IS NOT NULL ORDER BY s.id",
        String.class, type, refId);
  }

  /** 删掉本事务刚插、判重后多余的那条原因（{@code ApprovalCenter#addSuspendLocked}：先插再判重）；只删还挂着的 */
  public void deleteSuspend(long suspendId) {
    if (jdbc.update("DELETE FROM approval_suspend WHERE id = ? AND removed_at_utc IS NULL", suspendId) != 1) throw new IllegalStateException("刚插的挂起原因 " + suspendId + " 不见了");
  }

  public boolean removeSuspend(long suspendId, String by, LocalDateTime now) {
    return jdbc.update("UPDATE approval_suspend SET removed_at_utc = ?, removed_by = ? WHERE id = ? AND removed_at_utc IS NULL", now, by, suspendId) == 1;
  }

  /** 挂起：待领取 / 审核中 / 已挂起 → 已挂起（领取人清掉） */
  public boolean setSuspended(long id) {
    return jdbc.update("UPDATE approval SET status = 'SUSPENDED', claimed_by = NULL, claimed_by_name = NULL, claimed_at = NULL"
        + " WHERE id = ? AND status IN ('PENDING', 'CLAIMED', 'SUSPENDED')", id) == 1;
  }

  /** 挂起原因全部解除：已挂起 → 待领取（要重新领取，R-16-09） */
  public boolean unsuspend(long id) {
    return jdbc.update("UPDATE approval SET status = 'PENDING' WHERE id = ? AND status = 'SUSPENDED'", id) == 1;
  }

  // ---------------------------------------------------------------- 查询（列表、详情、角标）

  /**
   * 列表：只列 types 里的类型（看的人能审的）。mineOf 不为空 = "我的待办"（待领取的 + 自己领取的，R-16-01），否则"全部"（含已结束的）。
   * 截止时间近 → 远（R-16-04，已结束的排在最后、按结束时间新 → 旧）。最多 limit 条
   */
  public List<Approval> list(Collection<String> types, Long mineOf, int limit) {
    return list(types, mineOf, limit, null);
  }

  /**
   * 同上，多一个提交时间段（第 6 批 B6-9 LB-2、AC-35-06 L4：{@code a.created_at}，UTC；null = 不按时间筛）。
   * 索引以 EXPLAIN 实测为准（测试库，2026-12-22）：时间段选得出少数单时走 V52 的 {@code idx_approval_created}；排序是表达式，总要 filesort（最多 500 张）。
   */
  public List<Approval> list(Collection<String> types, Long mineOf, int limit, app.crm.common.web.DayRange range) {
    return list(types, mineOf, limit, range, 0);
  }

  /** 同上，从第 offset 张起（按数据范围看的人一页一页取、过滤，crm-scope-fix#1）；排序最后按 id，翻页稳定 */
  public List<Approval> list(Collection<String> types, Long mineOf, int limit, app.crm.common.web.DayRange range, int offset) {
    if (types.isEmpty()) return List.of();
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    String where = "a.type IN (" + marks + ")";
    if (mineOf != null) {
      where += " AND (a.status = 'PENDING' OR (a.status = 'CLAIMED' AND a.claimed_by = ?))";
      args.add(mineOf);
    }
    if (range != null) {
      where += range.sql("a.created_at");
      args.addAll(range.args());
    }
    args.add(limit);
    args.add(offset);
    return jdbc.query("SELECT " + COLS + " FROM approval a WHERE " + where
        + " ORDER BY (a.status IN ('APPROVED', 'REJECTED', 'WITHDRAWN')), CASE WHEN a.status IN ('APPROVED', 'REJECTED', 'WITHDRAWN') THEN NULL ELSE a.deadline_at_utc END,"
        + " a.finished_at DESC, a.id DESC LIMIT ? OFFSET ?", ApprovalRepo::row, args.toArray());
  }

  /** {@link #mineBefore} 那批单本身（按数据范围看的人要逐张过滤再数，crm-scope-fix#1） */
  public List<Approval> mineBeforeRows(Collection<String> types, long staffId, LocalDateTime beforeUtc) {
    if (types.isEmpty()) return List.of();
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    args.add(beforeUtc);
    return jdbc.query("SELECT " + COLS + " FROM approval a WHERE a.type IN (" + marks + ")"
        + " AND (a.status = 'PENDING' OR (a.status = 'CLAIMED' AND a.claimed_by = ?)) AND a.created_at < ?", ApprovalRepo::row, args.toArray());
  }

  /** {@link #claimableCount} 那批单本身（同上） */
  public List<Approval> claimableRows(Collection<String> types, long staffId) {
    if (types.isEmpty()) return List.of();
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    return jdbc.query("SELECT " + COLS + " FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'PENDING'"
        + " AND NOT (a.initiator_type = 'STAFF' AND a.initiator_id = ?)", ApprovalRepo::row, args.toArray());
  }

  /** {@link #claimedByCount} 那批单本身（同上） */
  public List<Approval> claimedByRows(Collection<String> types, long staffId) {
    if (types.isEmpty()) return List.of();
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    return jdbc.query("SELECT " + COLS + " FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'CLAIMED' AND a.claimed_by = ?", ApprovalRepo::row,
        args.toArray());
  }

  /**
   * "我的待办"里早于所选时间段的单数（第 6 批 B6-9b L4，主会话 2026-12-22 定：两个标签都按提交时间筛，"我的待办"被时间段挡掉的另提示条数、可一键看全部）：
   * 条件同 {@link #list} 的"我的待办"（待领取，或我领取着的），提交时间早于 {@code beforeUtc}。
   */
  public long mineBefore(Collection<String> types, long staffId, LocalDateTime beforeUtc) {
    if (types.isEmpty()) return 0;
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    args.add(beforeUtc);
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM approval a WHERE a.type IN (" + marks + ")"
        + " AND (a.status = 'PENDING' OR (a.status = 'CLAIMED' AND a.claimed_by = ?)) AND a.created_at < ?", Long.class, args.toArray());
    return n == null ? 0 : n;
  }

  /** 角标：这些类型里待领取、不是 staffId 发起的单数 */
  public long claimableCount(Collection<String> types, long staffId) {
    if (types.isEmpty()) return 0;
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'PENDING'"
        + " AND NOT (a.initiator_type = 'STAFF' AND a.initiator_id = ?)", Long.class, args.toArray());
    return n == null ? 0 : n;
  }

  /** 同 {@link #claimableCount}，按类型分组（界面改版 PR2 看板"待审批分布"，全部范围的人用）。走 approval 上按 (type, status) 的索引 */
  public java.util.Map<String, Long> claimableCountByType(Collection<String> types, long staffId) {
    java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
    if (types.isEmpty()) return out;
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    jdbc.query("SELECT a.type, COUNT(*) AS n FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'PENDING'"
        + " AND NOT (a.initiator_type = 'STAFF' AND a.initiator_id = ?) GROUP BY a.type", rs -> {
          out.put(rs.getString("type"), rs.getLong("n"));
        }, args.toArray());
    return out;
  }

  /** 能领的单数和其中最早的截止时刻（UTC），一条 SQL 取（首页待办，第 1 批 D4-b）：条件和 {@link #claimableCount} 一样；没有可领的单时截止是 null */
  public record Claimable(long count, LocalDateTime earliestDeadline) {}

  public Claimable claimable(Collection<String> types, long staffId) {
    if (types.isEmpty()) return new Claimable(0, null);
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    return jdbc.queryForObject("SELECT COUNT(*) AS n, MIN(a.deadline_at_utc) AS due FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'PENDING'"
        + " AND NOT (a.initiator_type = 'STAFF' AND a.initiator_id = ?)",
        (rs, i) -> new Claimable(rs.getLong("n"), rs.getObject("due", LocalDateTime.class)), args.toArray());
  }

  /** "我的待办"标签：这些类型里 staffId 领取着（审核中）的单数 */
  public long claimedByCount(Collection<String> types, long staffId) {
    if (types.isEmpty()) return 0;
    String marks = String.join(",", Collections.nCopies(types.size(), "?"));
    List<Object> args = new java.util.ArrayList<>(types);
    args.add(staffId);
    Long n = jdbc.queryForObject("SELECT COUNT(*) FROM approval a WHERE a.type IN (" + marks + ") AND a.status = 'CLAIMED' AND a.claimed_by = ?", Long.class,
        args.toArray());
    return n == null ? 0 : n;
  }

  /** 审批记录：审计里这张单的条目（新建、领取、释放、通过、驳回、撤回、挂起、解除挂起），按时间先后 */
  public List<History> history(long id) {
    return jdbc.query("SELECT at_utc, actor_type, actor_name, action, reason, after_json FROM audit_log WHERE object_type = 'approval' AND object_id = ? ORDER BY id",
        (rs, i) -> new History(rs.getObject(1, LocalDateTime.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)),
        String.valueOf(id));
  }
}
