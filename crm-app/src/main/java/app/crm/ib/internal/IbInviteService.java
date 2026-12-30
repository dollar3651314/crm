package app.crm.ib.internal;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalCenter;
import app.crm.common.audit.Audit;
import app.crm.common.audit.Audit.Actor;
import app.crm.common.error.BizException;
import app.crm.common.time.ClockConfig;
import app.crm.common.web.Paging;
import app.crm.customer.api.Customers;
import app.crm.customer.api.MaskedName;
import app.crm.ib.api.IbInvites;
import app.crm.ib.api.IbTrees;
import app.crm.ib.api.PromoCodes;
import app.crm.ib.internal.IbApplyRepo.Draft;
import app.crm.rebate.api.NewIbQuota;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * "邀请下级 IB"（第 5 批 B5-6；R-07-01、R-07-05；AC-07-03、05、12、63，AC-01-03、09）：注册事务里建邀请申请单；IB 门户的邀请链接和邀请记录。
 * 申请单之后和后台发起的一样走审批中心（{@link IbApplyHandler}），只是来源"IB 邀请"、发起人"系统"、上级预填邀请人。
 */
@Service
public class IbInviteService implements IbInvites {
  /** 邀请注册生成的申请单原因（原因必填；发起人是系统，写固定一句） */
  static final String REASON = "IB 邀请注册";

  private final JdbcTemplate jdbc;
  private final IbApplyRepo repo;
  private final ApprovalCenter approvals;
  private final NewIbQuota quota;
  private final IbTrees trees;
  private final Customers customers;
  private final PromoCodes promos;
  private final Audit audit;
  private final Clock clock;
  private final ApplicationEventPublisher events;

  public IbInviteService(JdbcTemplate jdbc, IbApplyRepo repo, @Lazy ApprovalCenter approvals, NewIbQuota quota, IbTrees trees, Customers customers,
      PromoCodes promos, Audit audit, Clock clock, ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.repo = repo;
    this.approvals = approvals;
    this.quota = quota;
    this.trees = trees;
    this.customers = customers;
    this.promos = promos;
    this.audit = audit;
    this.clock = clock;
    this.events = events;
  }

  /** 客户的 IB 节点（有效的）；不是 IB 返回 null */
  Long activeNode(long customerId) {
    List<Long> l = jdbc.queryForList("SELECT id FROM ib_node WHERE customer_id = ? AND status = 'ACTIVE'", Long.class, customerId);
    return l.isEmpty() ? null : l.get(0);
  }

  @Override
  public boolean isIb(long customerId) {
    return activeNode(customerId) != null;
  }

  @Override
  public String allocateNo() {
    return approvals.allocateNo();
  }

  @Override
  public boolean create(String no, long customerId, long inviterCustomerId, String ip) {
    Long inviter = activeNode(inviterCustomerId);
    if (inviter == null) return false;
    List<Long> chain = trees.chainOf(inviter);
    // 邀请人在第 5 级：被邀请人会是第 6 级（R-07-07 超过 5 级拦）→ 不生成（默认做法，已列给产品定）
    if (chain.isEmpty() || chain.size() + 1 > IbApplyService.MAX_LEVEL) return false;
    Long plan = quota.planOf(inviter);
    // 邀请人还没有返佣方案：上级的方案只读，这张单审不了 → 不生成（默认做法，已列给产品定）
    if (plan == null) return false;
    List<NewIbQuota.Row> rows;
    try {
      rows = quota.prefill(inviter, plan, chain).rows();
    } catch (BizException e) {
      // 方案没有生效版本
      return false;
    }
    LocalDateTime now = ClockConfig.utc(clock);
    Customers.Customer c = customers.get(customerId);
    repo.insert(no, null, customerId, IbApplyRepo.SRC_INVITE, inviter, null, inviter, plan, new Draft(chain, rows), REASON, now);
    approvals.createWithNo(no, IbApplyService.TYPE, no, IbApplyService.summary(c), IbApplyService.payload(customerId, inviter, inviterCustomerId), Approval.BY_SYSTEM, null, "系统",
        Actor.system(), ip);
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("parent", customers.get(inviterCustomerId).no());
    after.put("plan", quota.planName(plan));
    after.put("level", chain.size() + 1);
    audit.write(new Audit.Entry(Actor.system(), IbApplyService.CATEGORY, IbApplyService.OBJECT, no, "发起升级为 IB", Map.of(), after,
        Map.of("customer", c.no(), "source", IbApplyRepo.SRC_INVITE), ip, REASON, false));
    events.publishEvent(new IbApplyNotices.Submitted(no, customerId, IbApplyRepo.SRC_INVITE, inviter));
    return true;
  }

  // ------------------------------------------------------------------ IB 门户

  /**
   * IB 门户「推广链接」页的两个码（第一次打开时生成）：邀请下级 IB 的邀请码（/ri/码），和客户注册用的推广码（/r/码，crm-funds-list#1 补：
   * 以前推广码只在后台客户档案里看得到）。推广码就是注册时归属用的那个（{@link PromoCodes#resolve}），不是另一套。不是 IB → 404 NOT_IB。
   */
  public Map<String, Object> link(long customerId) {
    Long node = activeNode(customerId);
    if (node == null) throw notIb();
    return Map.of("inviteCode", promos.inviteCodeFor(node), "promoCode", promos.codeFor(node));
  }

  static final Paging.CursorCols CURSOR = new Paging.CursorCols("ib_application", "x", "created_at", "id");

  /**
   * 邀请记录（只给邀请人看，说明书 07 数据表"邀请记录"）：被邀请人（打码）、注册时间、审批状态（待审核 / 已成为下级 IB / 未通过）。
   * 不给驳回原因（AC-07-63）、不给客户号和申请单号（C162）。不是 IB → 404 NOT_IB。
   */
  public Paging.Page<Map<String, Object>> invites(long customerId, Integer size, String after) {
    Long node = activeNode(customerId);
    if (node == null) throw notIb();
    Paging pg = Paging.of(size, after);
    Long total = jdbc.queryForObject("SELECT COUNT(*) FROM ib_application x WHERE x.inviter_ib_id = ? AND x.source = ?", Long.class, node,
        IbApplyRepo.SRC_INVITE);
    List<Object> args = new ArrayList<>(List.of(node, IbApplyRepo.SRC_INVITE));
    String keyset = pg.keyset(CURSOR, false, args);
    args.add(pg.fetch());
    List<Map<String, Object>> rows = jdbc.query("SELECT x.id, x.created_at, x.status, c.name, c.email, c.created_at AS registered_at FROM ib_application x"
        + " JOIN customer c ON c.id = x.customer_id WHERE x.inviter_ib_id = ? AND x.source = ?" + keyset + " ORDER BY x.created_at DESC, x.id DESC LIMIT ?",
        (rs, i) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("id", rs.getLong("id"));
          m.put("at", rs.getObject("created_at", LocalDateTime.class));
          m.put("invitee", MaskedName.of(rs.getString("name"), rs.getString("email")));
          // 到秒（crm-regression-fix-b 🟡16：以前 toString 带毫秒，整秒时又不带秒）
          m.put("registeredAt", rs.getObject("registered_at", LocalDateTime.class).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          m.put("status", portalStatus(rs.getString("status")));
          return m;
        }, args.toArray());
    String next = null;
    if (rows.size() > pg.size()) {
      Map<String, Object> last = rows.get(pg.size() - 1);
      next = new Paging.Cursor((LocalDateTime) last.get("at"), (Long) last.get("id")).encode();
      rows = rows.subList(0, pg.size());
    }
    List<Map<String, Object>> items = new ArrayList<>();
    for (Map<String, Object> r : rows) {
      Map<String, Object> m = new LinkedHashMap<>(r);
      m.remove("at");
      m.remove("id");
      items.add(m);
    }
    return new Paging.Page<>(items, total == null ? 0 : total, pg.size(), next, Map.of());
  }

  /** 门户只分三种：待审核 / 已成为下级 IB / 未通过（撤回也算未通过） */
  static String portalStatus(String s) {
    if (IbApplyRepo.APPROVED.equals(s)) return "APPROVED";
    if (IbApplyRepo.PENDING.equals(s)) return "PENDING";
    return "REJECTED";
  }

  private static BizException notIb() {
    return new BizException(404, "NOT_IB", "你还不是 IB");
  }
}
