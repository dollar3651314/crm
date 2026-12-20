package app.crm.rebate.internal;

import app.crm.rebate.internal.Cells.Cap;
import app.crm.rebate.internal.Cells.Cell;
import app.crm.rebate.internal.Cells.Quota;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 返佣方案的普通读和草稿 / 待复核的写（发起一侧；不写生效时刻、不写段，生效一侧在 {@link ReviewRepo}）。
 * 发起事务里的调用顺序见 {@link RebateService}：先在审登记（锁顶级）、锁方案行，再普通读这里（快照晚于加锁）。
 */
@Component
public class PlanRepo {
  private final JdbcTemplate jdbc;

  public PlanRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  static String marks(int n) {
    return String.join(", ", Collections.nCopies(n, "?"));
  }

  /** 方案行 */
  public record Plan(long id, String name, String status) {}

  /** 版本行（content_json 原样带着，按类型解析） */
  public record Version(long id, long planId, int no, String status, String content, String reason, String approvalType, String approvalNo,
      LocalDateTime fromServer, LocalDateTime createdAt) {
    List<Cap> caps() {
      return Cells.capsFromJson(content);
    }
  }

  /** 链路额度版本行 */
  public record ChainVersion(long id, long bottom, int no, String status, String origin, long planId, String content, String reason, String approvalType,
      String approvalNo, LocalDateTime fromServer, LocalDateTime createdAt) {
    Quota quota() {
      return Cells.quotaFromJson(content);
    }
  }

  static Version version(ResultSet rs) throws SQLException {
    return new Version(rs.getLong("id"), rs.getLong("plan_id"), rs.getInt("version_no"), rs.getString("status"), rs.getString("content_json"),
        rs.getString("reason"), rs.getString("approval_type"), rs.getString("approval_no"), rs.getObject("effective_from_server", LocalDateTime.class),
        rs.getObject("created_at", LocalDateTime.class));
  }

  static ChainVersion chainVersion(ResultSet rs) throws SQLException {
    return new ChainVersion(rs.getLong("id"), rs.getLong("bottom_ib_id"), rs.getInt("version_no"), rs.getString("status"), rs.getString("origin"),
        rs.getLong("plan_id"), rs.getString("content_json"), rs.getString("reason"), rs.getString("approval_type"), rs.getString("approval_no"),
        rs.getObject("effective_from_server", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class));
  }

  static final String V_COLS = "SELECT v.id, v.plan_id, v.version_no, v.status, v.content_json, v.reason, v.approval_type, v.approval_no,"
      + " v.effective_from_server, v.created_at FROM plan_version v";
  static final String C_COLS = "SELECT v.id, v.bottom_ib_id, v.version_no, v.status, v.origin, v.plan_id, v.content_json, v.reason, v.approval_type,"
      + " v.approval_no, v.effective_from_server, v.created_at FROM chain_quota_version v";

  // ------------------------------------------------------------------ 普通读

  public Plan plan(long id) {
    List<Plan> l = jdbc.query("SELECT id, name, status FROM rebate_plan WHERE id = ?", (rs, i) -> new Plan(rs.getLong(1), rs.getString(2), rs.getString(3)), id);
    return l.isEmpty() ? null : l.get(0);
  }

  public Map<Long, Plan> plans(Collection<Long> ids) {
    Map<Long, Plan> out = new LinkedHashMap<>();
    if (ids.isEmpty()) return out;
    jdbc.query("SELECT id, name, status FROM rebate_plan WHERE id IN (" + marks(ids.size()) + ")", rs -> {
      out.put(rs.getLong(1), new Plan(rs.getLong(1), rs.getString(2), rs.getString(3)));
    }, ids.toArray());
    return out;
  }

  public boolean nameTaken(String name) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM rebate_plan WHERE name = ?", Integer.class, name) > 0;
  }

  /** 这个方案的所有版本（新的在前） */
  public List<Version> versions(long planId) {
    return jdbc.query(V_COLS + " WHERE v.plan_id = ? ORDER BY v.version_no DESC", (rs, i) -> version(rs), planId);
  }

  public Version activeVersion(long planId) {
    List<Version> l = jdbc.query(V_COLS + " WHERE v.plan_id = ? AND v.status = 'ACTIVE'", (rs, i) -> version(rs), planId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 草稿或待复核的版本（同一方案最多一个待复核；草稿按最新的） */
  public Version openVersion(long planId) {
    List<Version> l = jdbc.query(V_COLS + " WHERE v.plan_id = ? AND v.status IN ('DRAFT', 'PENDING') ORDER BY v.status = 'PENDING' DESC, v.id DESC",
        (rs, i) -> version(rs), planId);
    return l.isEmpty() ? null : l.get(0);
  }

  public int nextPlanVersionNo(long planId) {
    return jdbc.queryForObject("SELECT COALESCE(MAX(version_no), 0) + 1 FROM plan_version WHERE plan_id = ?", Integer.class, planId);
  }

  public int nextChainVersionNo(long bottom) {
    return jdbc.queryForObject("SELECT COALESCE(MAX(version_no), 0) + 1 FROM chain_quota_version WHERE bottom_ib_id = ?", Integer.class, bottom);
  }

  /** 生效中的链路额度版本（链底 → 版本） */
  public Map<Long, ChainVersion> activeChains(Collection<Long> bottoms) {
    Map<Long, ChainVersion> out = new LinkedHashMap<>();
    if (bottoms.isEmpty()) return out;
    jdbc.query(C_COLS + " WHERE v.bottom_ib_id IN (" + marks(bottoms.size()) + ") AND v.status = 'ACTIVE' ORDER BY v.bottom_ib_id", rs -> {
      ChainVersion c = chainVersion(rs);
      out.put(c.bottom(), c);
    }, bottoms.toArray());
    return out;
  }

  /** 待复核的链路额度版本（链底 → 版本） */
  public Map<Long, ChainVersion> pendingChains(Collection<Long> bottoms) {
    Map<Long, ChainVersion> out = new LinkedHashMap<>();
    if (bottoms.isEmpty()) return out;
    jdbc.query(C_COLS + " WHERE v.bottom_ib_id IN (" + marks(bottoms.size()) + ") AND v.status = 'PENDING' ORDER BY v.bottom_ib_id", rs -> {
      ChainVersion c = chainVersion(rs);
      out.put(c.bottom(), c);
    }, bottoms.toArray());
    return out;
  }

  public ChainVersion draftChain(long bottom) {
    List<ChainVersion> l = jdbc.query(C_COLS + " WHERE v.bottom_ib_id = ? AND v.status = 'DRAFT' AND v.origin = 'QUOTA' ORDER BY v.id DESC LIMIT 1",
        (rs, i) -> chainVersion(rs), bottom);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 这张审批单里的版本 */
  public List<Version> planVersionsOf(String approvalNo) {
    return jdbc.query(V_COLS + " WHERE v.approval_no = ? ORDER BY v.id", (rs, i) -> version(rs), approvalNo);
  }

  public List<ChainVersion> chainVersionsOf(String approvalNo) {
    return jdbc.query(C_COLS + " WHERE v.approval_no = ? ORDER BY v.id", (rs, i) -> chainVersion(rs), approvalNo);
  }

  /** 用这个方案的 IB（ib_node.plan_id 冗余列，列表用） */
  public List<Long> ibsUsing(long planId) {
    return jdbc.queryForList("SELECT id FROM ib_node WHERE plan_id = ? ORDER BY id", Long.class, planId);
  }

  /** 每个方案用的链数（有生效中链路额度版本、链底当前方案是它） */
  public Map<Long, Long> chainCounts() {
    Map<Long, Long> out = new LinkedHashMap<>();
    jdbc.query("SELECT n.plan_id, COUNT(*) FROM chain_quota_version v JOIN ib_node n ON n.id = v.bottom_ib_id WHERE v.status = 'ACTIVE' AND n.plan_id IS NOT NULL"
        + " GROUP BY n.plan_id", rs -> {
          out.put(rs.getLong(1), rs.getLong(2));
        });
    return out;
  }

  /** 镜像里在用（没删）的用户组、产品组、产品（R-09-03、R-08-09） */
  public List<String> groups() {
    return jdbc.queryForList("SELECT name FROM mt_group ORDER BY name", String.class);
  }

  /** 品种：代码 → 路径（只要没删的） */
  public Map<String, String> liveSymbols() {
    Map<String, String> out = new LinkedHashMap<>();
    jdbc.query("SELECT symbol, path FROM mt_symbol WHERE deleted_at IS NULL ORDER BY symbol", rs -> {
      out.put(rs.getString(1), rs.getString(2) == null ? "" : rs.getString(2));
    });
    return out;
  }

  /** 已删除的品种 */
  public List<String> deletedSymbols() {
    return jdbc.queryForList("SELECT symbol FROM mt_symbol WHERE deleted_at IS NOT NULL ORDER BY symbol", String.class);
  }

  /** 产品组 = 品种路径去掉最后一节（品种本身）："Forex\Major\EURUSD" → "Forex\Major" */
  static String symbolGroupOf(String path) {
    if (path == null) return "";
    int i = path.lastIndexOf('\\');
    return i < 0 ? "" : path.substring(0, i);
  }

  // ------------------------------------------------------------------ 草稿 / 待复核的写

  public long insertPlan(String name, long by, LocalDateTime now) {
    jdbc.update("INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (?, 'DRAFT', ?, ?, ?)", name, by, now, now);
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  /** 锁方案行（「版本」层；同一方案同时一个待复核版本：先锁方案行再查，R-09-04、6.8） */
  public Plan lockPlan(long planId) {
    List<Plan> l = jdbc.query("SELECT p.id, p.name, p.status FROM rebate_plan p WHERE p.id = ? FOR UPDATE OF p",
        (rs, i) -> new Plan(rs.getLong(1), rs.getString(2), rs.getString(3)), planId);
    return l.isEmpty() ? null : l.get(0);
  }

  public long insertPlanVersion(long planId, int no, String status, String content, String reason, String approvalType, String approvalNo, long by,
      LocalDateTime now) {
    jdbc.update("INSERT INTO plan_version (plan_id, version_no, status, content_json, reason, approval_type, approval_no, created_by, created_at, updated_at)"
        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", planId, no, status, content, reason, approvalType, approvalNo, by, now, now);
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  public void updateDraft(long versionId, String content, LocalDateTime now) {
    jdbc.update("UPDATE plan_version SET content_json = ?, updated_at = ? WHERE id = ? AND status = 'DRAFT'", content, now, versionId);
  }

  /** 草稿 → 待复核（条件更新：已经不是草稿返回 false） */
  public boolean submitDraft(long versionId, String content, String reason, String approvalType, String approvalNo, LocalDateTime now) {
    return jdbc.update("UPDATE plan_version SET status = 'PENDING', content_json = ?, reason = ?, approval_type = ?, approval_no = ?, updated_at = ?"
        + " WHERE id = ? AND status = 'DRAFT'", content, reason, approvalType, approvalNo, now, versionId) == 1;
  }

  public long insertChainVersion(long bottom, int no, String status, String origin, long planId, String content, String reason, String approvalType,
      String approvalNo, long by, LocalDateTime now) {
    jdbc.update("INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, reason, approval_type, approval_no,"
        + " created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", bottom, no, status, origin, planId, content, reason, approvalType,
        approvalNo, by, now, now);
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
  }

  public boolean submitChainDraft(long versionId, long planId, String content, String reason, String approvalType, String approvalNo, LocalDateTime now) {
    return jdbc.update("UPDATE chain_quota_version SET status = 'PENDING', plan_id = ?, content_json = ?, reason = ?, approval_type = ?, approval_no = ?,"
        + " updated_at = ? WHERE id = ? AND status = 'DRAFT'", planId, content, reason, approvalType, approvalNo, now, versionId) == 1;
  }

  /** 各方案生效中版本的上限（列表用） */
  public Map<Cell, BigDecimal> activeCaps(long planId) {
    Version v = activeVersion(planId);
    return v == null ? Map.of() : Cells.capMap(v.caps());
  }

  /** 方案列表一页：whereAndOrder 是 RebateService 拼好的游标条件和排序（参数在 args 里），返回 (id, created_at) */
  public void forPlanPage(String whereAndOrder, List<Object> args, java.util.function.BiConsumer<Long, LocalDateTime> each) {
    jdbc.query("SELECT p.id, p.created_at FROM rebate_plan p" + whereAndOrder, rs -> {
      each.accept(rs.getLong(1), rs.getObject(2, LocalDateTime.class));
    }, args.toArray());
  }

  public long planCount() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM rebate_plan", Long.class);
  }

  public List<Long> allPlanIds() {
    return new ArrayList<>(jdbc.queryForList("SELECT id FROM rebate_plan ORDER BY id", Long.class));
  }
}
