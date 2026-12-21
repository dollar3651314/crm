package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.rebate.api.NewIbQuota;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * IB 申请单 {@code ib_application}（第 5 批 B5-6）的读写和草稿 JSON。
 * 加锁读只有 {@link #lockByNo}（全局锁顺序「IB 申请单」层，在客户行之前：审批时要先拿到最新的拟定上级，才知道锁哪棵树）。
 */
@Component
public class IbApplyRepo {
  static final JsonMapper JSON = JsonMapper.builder().build();

  public static final String PENDING = "PENDING";
  public static final String APPROVED = "APPROVED";
  public static final String REJECTED = "REJECTED";
  public static final String WITHDRAWN = "WITHDRAWN";
  public static final String SRC_ADMIN = "ADMIN";
  public static final String SRC_INVITE = "INVITE";

  private final JdbcTemplate jdbc;

  public IbApplyRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 草稿：链上已有的人（顶级 → 上级）、每格一行（每层一个值，顶级 → 新 IB） */
  public record Draft(List<Long> members, List<NewIbQuota.Row> rows) {}

  /** 一张申请单 */
  public record App(long id, String no, String status, long customerId, String source, Long inviterIbId, Long initiatorStaffId, Long parentIbId, long planId,
      Draft draft, int rev, String reason, String rejectReason, Long ibId, LocalDateTime effectiveServer, LocalDateTime createdAt, LocalDateTime finishedAt) {}

  static final String COLS = "SELECT x.id, x.order_no, x.status, x.customer_id, x.source, x.inviter_ib_id, x.initiator_staff_id, x.parent_ib_id, x.plan_id,"
      + " x.draft_json, x.rev, x.reason, x.reject_reason, x.ib_id, x.effective_server, x.created_at, x.finished_at FROM ib_application x";

  static App map(ResultSet rs) throws SQLException {
    return new App(rs.getLong("id"), rs.getString("order_no"), rs.getString("status"), rs.getLong("customer_id"), rs.getString("source"),
        rs.getObject("inviter_ib_id", Long.class), rs.getObject("initiator_staff_id", Long.class), rs.getObject("parent_ib_id", Long.class),
        rs.getLong("plan_id"), draftFromJson(rs.getString("draft_json")), rs.getInt("rev"), rs.getString("reason"), rs.getString("reject_reason"),
        rs.getObject("ib_id", Long.class), rs.getObject("effective_server", LocalDateTime.class), rs.getObject("created_at", LocalDateTime.class),
        rs.getObject("finished_at", LocalDateTime.class));
  }

  static String draftJson(Draft d) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (NewIbQuota.Row r : d.rows()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("group", r.cell().group());
      m.put("symbolGroup", r.cell().symbolGroup());
      m.put("symbol", r.cell().symbol());
      List<String> v = new ArrayList<>();
      for (BigDecimal x : r.values()) v.add(x == null ? null : x.toPlainString());
      m.put("values", v);
      rows.add(m);
    }
    return JSON.writeValueAsString(Map.of("members", d.members(), "rows", rows));
  }

  static Draft draftFromJson(String json) {
    JsonNode root = JSON.readTree(json);
    List<Long> members = new ArrayList<>();
    for (JsonNode m : root.path("members")) members.add(m.asLong());
    List<NewIbQuota.Row> rows = new ArrayList<>();
    for (JsonNode n : root.path("rows")) {
      List<BigDecimal> v = new ArrayList<>();
      for (JsonNode x : n.path("values")) v.add(x.isNull() ? null : new BigDecimal(x.asString()));
      rows.add(new NewIbQuota.Row(new NewIbQuota.Cell(n.path("group").asString(), n.path("symbolGroup").asString(), n.path("symbol").asString()), null, v));
    }
    return new Draft(members, rows);
  }

  public App byNo(String no) {
    List<App> l = jdbc.query(COLS + " WHERE x.order_no = ?", (rs, i) -> map(rs), no);
    return l.isEmpty() ? null : l.get(0);
  }

  public App byRequest(String requestId) {
    List<App> l = jdbc.query(COLS + " WHERE x.request_id = ?", (rs, i) -> map(rs), requestId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 这位客户在审的单（普通读，页面按钮用） */
  public App openOf(long customerId) {
    List<App> l = jdbc.query(COLS + " WHERE x.open_customer_id = ?", (rs, i) -> map(rs), customerId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 这位客户以前被驳回的单（审批页"以前被驳回"，R-07-13） */
  public List<App> rejectedOf(long customerId) {
    return jdbc.query(COLS + " WHERE x.customer_id = ? AND x.status = 'REJECTED' ORDER BY x.id DESC LIMIT 10", (rs, i) -> map(rs), customerId);
  }

  /** 审批时锁申请单（「IB 申请单」层，审批处理器 lockSubject 的第一把锁）；没有回 null */
  public App lockByNo(String no) {
    List<App> l = jdbc.query(COLS + " WHERE x.order_no = ? FOR UPDATE OF x", (rs, i) -> map(rs), no);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 新建（在审）；同一客户已有在审的撞 uk_ib_application_open，调用方转 409 */
  public void insert(String no, String requestId, long customerId, String source, Long inviterIbId, Long initiatorStaffId, Long parentIbId, long planId,
      Draft d, String reason, LocalDateTime now) {
    jdbc.update("INSERT INTO ib_application (order_no, request_id, status, customer_id, source, inviter_ib_id, initiator_staff_id, parent_ib_id, plan_id,"
        + " draft_json, rev, reason, created_at, updated_at) VALUES (?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)", no, requestId, customerId, source,
        inviterIbId, initiatorStaffId, parentIbId, planId, draftJson(d), reason, now, now);
  }

  /** 审核人保存草稿（第 1～3 步）：只在在审、版本号对得上时改，改了版本号加一；返回改了没有 */
  public boolean saveDraft(String no, int rev, Long parentIbId, long planId, Draft d, LocalDateTime now) {
    return jdbc.update("UPDATE ib_application SET parent_ib_id = ?, plan_id = ?, draft_json = ?, rev = rev + 1, updated_at = ? WHERE order_no = ?"
        + " AND status = 'PENDING' AND rev = ?", parentIbId, planId, draftJson(d), now, no, rev) == 1;
  }

  /** 通过：在审 → 已通过，记新 IB 和生效时刻（处理器从 EffectiveTime.forReview() 拿到的同一份，拆开传） */
  public void approve(String no, long ibId, LocalDateTime mt5Utc, LocalDateTime server, int offset, LocalDateTime crmAtUtc) {
    int n = jdbc.update("UPDATE ib_application SET status = 'APPROVED', ib_id = ?, effective_mt5_utc = ?, effective_server = ?, effective_offset = ?,"
        + " updated_at = ?, finished_at = ? WHERE order_no = ? AND status = 'PENDING'", ibId, mt5Utc, server, offset, crmAtUtc, crmAtUtc, no);
    if (n != 1) throw new BizException(409, "NOT_PENDING", "这张申请已经不在审核中");
  }

  /** 驳回 / 撤回：在审 → 终态 */
  public boolean finish(String no, String status, String rejectReason, LocalDateTime now) {
    return jdbc.update("UPDATE ib_application SET status = ?, reject_reason = ?, updated_at = ?, finished_at = ? WHERE order_no = ? AND status = 'PENDING'",
        status, rejectReason, now, now, no) == 1;
  }

  /** 驳回 / 撤回（审批处理器里调；时间取数据库的 UTC 时间：处理器用 EffectiveTime，不另拿 Clock，EffectiveTimeOnlyTest） */
  public void finishNow(String no, String status, String rejectReason) {
    jdbc.update("UPDATE ib_application SET status = ?, reject_reason = ?, updated_at = UTC_TIMESTAMP(3), finished_at = UTC_TIMESTAMP(3) WHERE order_no = ?"
        + " AND status = 'PENDING'", status, rejectReason, no);
  }

  // 下面几个普通读只拿建好后不变的东西（IB 节点 ↔ 客户一一对应、建了不改；推广码撞没撞），审批事务里锁过 ib_node 之后也能用（LockOrder.PLAIN_READ_OK 登记）

  /** IB 节点的客户 id */
  public Long customerOfNode(long ibId) {
    List<Long> l = jdbc.queryForList("SELECT customer_id FROM ib_node WHERE id = ?", Long.class, ibId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 客户的 IB 节点（客户不是 IB / 传 null 返回 null） */
  public Long nodeOfCustomer(Long customerId) {
    if (customerId == null) return null;
    List<Long> l = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ?", Long.class, customerId);
    return l.isEmpty() ? null : l.get(0);
  }

  /** 一个账号和它当前归属段的 IB（没有段为 null） */
  public record Owned(long login, Long ibId) {}

  /**
   * 「账号」层加锁读（IB 申请通过的 lockSubject 里、锁过客户行之后调）：这位客户的全部账号（FOR SHARE，按 customer_id 索引锁住这一段，
   * 别人这时给他新开账号要等）→ 这些账号当前的归属段（FOR UPDATE）。读的是最新提交的，不是审批中心先普通读审批单时定下的快照：
   * 以前用 {@link #followingAccounts} 普通读选"跟着客户走的账号"，等客户行锁期间别人刚通过的"账号归属变更"看不到，会把单独挂走的账号又搬回来
   * （#99 审查 🔴，问题索引"RR 快照早于加锁"第 5 次）。
   */
  public List<Owned> lockAccounts(long customerId) {
    // #99 复审第 1 点（B5-7 实测，IbMoveDbTest.syncDoesNotBlockApprove）：MT5 同步按登录号 UPDATE mt_account、不改 customer_id，只锁主键记录；
    // 这里按 (customer_id, login) 覆盖索引加共享锁，和它不冲突，同步再长也不用等。会等的是别的事务锁着这些账号的当前归属段（下面那句 FOR UPDATE，
    // 例如同一账号的归属变更在批）或正给这位客户插新账号。兜底：只等 ACCOUNT_WAIT_SECONDS 秒，等不到回 409 ACCOUNTS_BUSY（整个审批事务回滚，
    // 单子留在审核中），不让审批事务卡到 30 秒限时
    Integer before = jdbc.queryForObject("SELECT @@SESSION.innodb_lock_wait_timeout", Integer.class);
    jdbc.execute("SET SESSION innodb_lock_wait_timeout = " + ACCOUNT_WAIT_SECONDS);
    try {
      return lockAccountsNow(customerId);
    } catch (org.springframework.dao.PessimisticLockingFailureException e) {
      throw new BizException(409, ACCOUNTS_BUSY, "交易账号正被别的操作锁住，请稍后再批");
    } finally {
      jdbc.execute("SET SESSION innodb_lock_wait_timeout = " + (before == null ? 50 : before));
    }
  }

  /** 等账号锁最多几秒（审批事务限时 30 秒，见 {@link #lockAccounts}） */
  public static final int ACCOUNT_WAIT_SECONDS = 10;
  /** 等账号锁超时 */
  public static final String ACCOUNTS_BUSY = "ACCOUNTS_BUSY";

  private List<Owned> lockAccountsNow(long customerId) {
    List<Long> logins = jdbc.queryForList("SELECT a.login FROM mt_account a WHERE a.customer_id = ? ORDER BY a.login FOR SHARE OF a", Long.class, customerId);
    if (logins.isEmpty()) return List.of();
    java.util.Map<Long, Long> cur = new java.util.HashMap<>();
    jdbc.query("SELECT o.login, o.ib_id FROM account_attr_log o WHERE o.login IN (" + String.join(", ", java.util.Collections.nCopies(logins.size(), "?"))
        + ") AND o.effective_to_mt5_utc IS NULL ORDER BY o.id FOR UPDATE OF o", rs -> {
          cur.put(rs.getLong(1), rs.getObject(2, Long.class));
        }, logins.toArray());
    List<Owned> out = new ArrayList<>();
    for (Long l : logins) out.add(new Owned(l, cur.get(l)));
    return out;
  }

  /** 客户的账号里跟着客户的（当前归属 = 默认上级 defaultNode；默认上级为空时 = 当前没有上级的）。普通读，只给页面预览用；审批通过用 {@link #lockAccounts} */
  public List<Long> followingAccounts(long customerId, Long defaultNode) {
    return jdbc.queryForList("SELECT a.login FROM mt_account a WHERE a.customer_id = ? AND (SELECT o.ib_id FROM account_attr_log o WHERE o.login = a.login"
        + " AND o.effective_to_mt5_utc IS NULL ORDER BY o.id DESC LIMIT 1) <=> ? ORDER BY a.login", Long.class, customerId, defaultNode);
  }
}
