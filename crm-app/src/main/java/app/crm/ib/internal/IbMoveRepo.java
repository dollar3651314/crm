package app.crm.ib.internal;

import app.crm.common.error.BizException;
import app.crm.rebate.api.MoveQuota;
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
 * 换上级单 {@code ib_move_order}（第 5 批 B5-7，V45）的读写和草稿 JSON。
 * 没有加锁读：发起后只有状态会变，状态由审批单的锁排队、写成带 {@code status = 'PENDING'} 条件的 UPDATE（LockOrder 规则 14 的写法），
 * 草稿（影响清单、各链额度）发起后不改，审批事务里普通读也是对的。
 */
@Component
public class IbMoveRepo {
  static final JsonMapper JSON = JsonMapper.builder().build();
  public static final String PENDING = "PENDING";
  public static final String APPROVED = "APPROVED";
  public static final String REJECTED = "REJECTED";
  public static final String WITHDRAWN = "WITHDRAWN";
  public static final String KIND_MOVE = "IB_MOVE";

  private final JdbcTemplate jdbc;

  public IbMoveRepo(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** 一个受影响的 IB：层级从几变几、上级变没变 */
  public record Affected(long ib, int from, int to, boolean parentChanged) {}

  /** 要改默认上级的客户：客户 id、跟着他的账号现在挂的 IB（原默认上级）、改到的 IB（空 = 没有上级）和它的客户 id */
  public record Moving(long customer, Long fromIb, Long toIb, Long toCustomer) {}

  /** 草稿：受影响的 IB、各链（新人员 + 额度）、要改默认上级的客户（被搬 IB 本人；不连同下线时还有直属下级） */
  public record Draft(List<Affected> affected, List<MoveQuota.Chain> chains, List<Moving> customers) {}

  public record Order(long id, String no, String status, long ibId, Long oldParentIbId, long newParentIbId, boolean withSubtree, long planId, Draft draft,
      String reason, String rejectReason, long initiatorStaffId, LocalDateTime effectiveServer, LocalDateTime createdAt, LocalDateTime finishedAt) {}

  static final String COLS = "SELECT x.id, x.order_no, x.status, x.ib_id, x.old_parent_ib_id, x.new_parent_ib_id, x.with_subtree, x.plan_id, x.draft_json,"
      + " x.reason, x.reject_reason, x.initiator_staff_id, x.effective_server, x.created_at, x.finished_at FROM ib_move_order x";

  static Order map(ResultSet rs) throws SQLException {
    return new Order(rs.getLong("id"), rs.getString("order_no"), rs.getString("status"), rs.getLong("ib_id"), rs.getObject("old_parent_ib_id", Long.class),
        rs.getLong("new_parent_ib_id"), rs.getBoolean("with_subtree"), rs.getLong("plan_id"), fromJson(rs.getString("draft_json")), rs.getString("reason"),
        rs.getString("reject_reason"), rs.getLong("initiator_staff_id"), rs.getObject("effective_server", LocalDateTime.class),
        rs.getObject("created_at", LocalDateTime.class), rs.getObject("finished_at", LocalDateTime.class));
  }

  static String toJson(Draft d) {
    List<Map<String, Object>> affected = new ArrayList<>();
    for (Affected a : d.affected()) affected.add(Map.of("ib", a.ib(), "from", a.from(), "to", a.to(), "parentChanged", a.parentChanged()));
    List<Map<String, Object>> chains = new ArrayList<>();
    for (MoveQuota.Chain c : d.chains()) {
      List<Map<String, Object>> rows = new ArrayList<>();
      for (NewIbQuota.Row r : c.rows()) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("group", r.cell().group());
        m.put("symbolGroup", r.cell().symbolGroup());
        m.put("symbol", r.cell().symbol());
        List<String> v = new ArrayList<>();
        for (BigDecimal x : r.values()) v.add(x == null ? null : x.toPlainString());
        m.put("values", v);
        rows.add(m);
      }
      chains.add(Map.of("bottom", c.bottom(), "members", c.members(), "rows", rows));
    }
    List<Map<String, Object>> customers = new ArrayList<>();
    for (Moving c : d.customers()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("customer", c.customer());
      m.put("fromIb", c.fromIb());
      m.put("toIb", c.toIb());
      m.put("toCustomer", c.toCustomer());
      customers.add(m);
    }
    return JSON.writeValueAsString(Map.of("affected", affected, "chains", chains, "customers", customers));
  }

  static Draft fromJson(String json) {
    JsonNode root = JSON.readTree(json);
    List<Affected> affected = new ArrayList<>();
    for (JsonNode a : root.path("affected")) {
      affected.add(new Affected(a.path("ib").asLong(), a.path("from").asInt(), a.path("to").asInt(), a.path("parentChanged").asBoolean()));
    }
    List<MoveQuota.Chain> chains = new ArrayList<>();
    for (JsonNode c : root.path("chains")) {
      List<Long> members = new ArrayList<>();
      for (JsonNode m : c.path("members")) members.add(m.asLong());
      List<NewIbQuota.Row> rows = new ArrayList<>();
      for (JsonNode n : c.path("rows")) {
        List<BigDecimal> v = new ArrayList<>();
        for (JsonNode x : n.path("values")) v.add(x.isNull() ? null : new BigDecimal(x.asString()));
        rows.add(new NewIbQuota.Row(new NewIbQuota.Cell(n.path("group").asString(), n.path("symbolGroup").asString(), n.path("symbol").asString()), null, v));
      }
      chains.add(new MoveQuota.Chain(c.path("bottom").asLong(), members, rows));
    }
    List<Moving> customers = new ArrayList<>();
    for (JsonNode c : root.path("customers")) customers.add(new Moving(c.path("customer").asLong(), longOrNull(c.path("fromIb")), longOrNull(c.path("toIb")),
        longOrNull(c.path("toCustomer"))));
    return new Draft(affected, chains, customers);
  }

  private static Long longOrNull(JsonNode n) {
    return n == null || n.isNull() || n.isMissingNode() ? null : n.asLong();
  }

  public Order byNo(String no) {
    List<Order> l = jdbc.query(COLS + " WHERE x.order_no = ?", (rs, i) -> map(rs), no);
    return l.isEmpty() ? null : l.get(0);
  }

  public Order byRequest(String requestId) {
    List<Order> l = jdbc.query(COLS + " WHERE x.request_id = ?", (rs, i) -> map(rs), requestId);
    return l.isEmpty() ? null : l.get(0);
  }

  public void insert(String no, String requestId, long ibId, Long oldParent, long newParent, boolean withSubtree, long planId, Draft d, String reason,
      long initiator, LocalDateTime now) {
    jdbc.update("INSERT INTO ib_move_order (order_no, request_id, kind, status, ib_id, old_parent_ib_id, new_parent_ib_id, with_subtree, plan_id, draft_json,"
        + " reason, initiator_staff_id, created_at, updated_at) VALUES (?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", no, requestId, KIND_MOVE, ibId,
        oldParent, newParent, withSubtree, planId, toJson(d), reason, initiator, now, now);
  }

  /** 通过：在审 → 已生效，记生效时刻；不在在审 → 409（带条件的 UPDATE，规则 14） */
  public void approve(String no, LocalDateTime mt5Utc, LocalDateTime server, int offset, LocalDateTime crmAtUtc) {
    int n = jdbc.update("UPDATE ib_move_order SET status = 'APPROVED', effective_mt5_utc = ?, effective_server = ?, effective_offset = ?, updated_at = ?,"
        + " finished_at = ? WHERE order_no = ? AND status = 'PENDING'", mt5Utc, server, offset, crmAtUtc, crmAtUtc, no);
    if (n != 1) throw new BizException(409, "NOT_PENDING", "这张单已经不在审批中");
  }

  /** 驳回 / 撤回（处理器里调；时间取数据库的 UTC，处理器不另拿 Clock） */
  public void finishNow(String no, String status, String rejectReason) {
    jdbc.update("UPDATE ib_move_order SET status = ?, reject_reason = ?, updated_at = UTC_TIMESTAMP(3), finished_at = UTC_TIMESTAMP(3) WHERE order_no = ?"
        + " AND status = 'PENDING'", status, rejectReason, no);
  }
}
