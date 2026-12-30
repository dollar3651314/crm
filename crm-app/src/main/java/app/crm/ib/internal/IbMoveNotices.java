package app.crm.ib.internal;

import app.crm.admin.api.StaffDirectory;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.customer.api.MaskedName;
import app.crm.ib.api.IbTrees;
import app.crm.notify.api.Notices;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 换上级的通知（说明书 32 的 E-26、E-27；事务提交之后另发，不在审批事务里普通读，LockOrder 规则 8）。
 * <ul>
 *   <li>E-26 待审批：有换上级审批权限（IB-03）的在职员工，发起人自己除外（不能自己批，R-10-09）；</li>
 *   <li>E-27 生效：发起人、被搬 IB 客户的对接销售后台站内信；被搬的 IB、新旧上级 IB 门户站内信。</li>
 * </ul>
 * 发不出去只记日志，不影响已生效的结构。同一张单同一人只一条（sourceKey）。
 */
@Component
public class IbMoveNotices {
  private static final Logger log = LoggerFactory.getLogger(IbMoveNotices.class);
  static final String OBJ = "ib_move_order";
  static final String REVIEW_PERM = "IB-03";

  /** 发起（发起事务里发布） */
  public record Submitted(String no, long initiatorStaffId) {}

  /** 生效（审批事务里发布）：ibs = 被搬的 IB、新上级、原上级（顶级时没有） */
  public record Effective(String no, long initiatorStaffId, List<Long> ibs, LocalDateTime effectiveServer) {}

  private final Customers customers;
  private final IbTrees trees;
  private final Notices notices;
  private final StaffDirectory staffDir;

  /**
   * 提交后回调里直接写的（站内信、发件箱）各自另开事务（#273 审查 🟡2，crm-regression-fix-a#3）：监听器在提交后、清理前跑，线程上还挂着刚提交完的连接，
   * 不开事务直接写会落进那条连接、回调全部跑完清理时才提交（arch/AfterCommitTxGuard 查）
   */
  private final TransactionTemplate own;

  public IbMoveNotices(Customers customers, IbTrees trees, Notices notices, StaffDirectory staffDir, PlatformTransactionManager txm) {
    this.own = new TransactionTemplate(txm);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.customers = customers;
    this.trees = trees;
    this.notices = notices;
    this.staffDir = staffDir;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Submitted e) {
    Map<String, Object> params = Map.of("no", e.no());
    try {
      for (long id : staffDir.activeWithPerm(REVIEW_PERM)) {
        if (id == e.initiatorStaffId()) continue;
        try {
          own.executeWithoutResult(s -> notices.add(id, "APPROVAL", "E-26", params, OBJ, e.no(), "E-26:" + e.no() + ":" + id));
        } catch (RuntimeException ex) {
          log.warn("{} E-26 站内信没发出去：{}", e.no(), id, ex);
        }
      }
    } catch (RuntimeException ex) {
      log.warn("{} E-26 查审核人失败", e.no(), ex);
    }
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Effective e) {
    String at = e.effectiveServer() == null ? "" : e.effectiveServer().toString().replace('T', ' ');
    Map<Long, IbTrees.Node> nodes;
    try {
      nodes = trees.nodes(e.ibs());
    } catch (RuntimeException ex) {
      log.warn("{} E-27 读 IB 失败", e.no(), ex);
      nodes = Map.of();
    }
    IbTrees.Node moved = nodes.get(e.ibs().get(0));
    // 给新上级、原上级 IB 的信只给被搬 IB 的打码名，不给客户号（说明书 36 MG-6、C162；#141 审查，同 E-11_FTD）
    // 员工站内信（下面 params "ib"）照旧给完整客户号（MG-8）
    Customers.Customer mc = moved == null ? null : customers.get(moved.customerId());
    String who = mc == null ? "" : CustomerNo.display(mc.no());
    String masked = mc == null ? "***" : MaskedName.of(mc.name(), mc.email());
    Set<Long> sent = new LinkedHashSet<>();
    for (Long ib : e.ibs()) {
      IbTrees.Node n = nodes.get(ib);
      if (n == null || !sent.add(n.customerId())) continue;
      try {
        boolean self = moved != null && n.id() == moved.id();
        customers.inOwnTxLocked(n.customerId(), () -> customers.addNotice(n.customerId(), "E-27", self ? "你的上级已变更" : "下级 IB 变更", self ? "Your upline has changed" : "Sub-IB change",
            self ? "你的上级 IB 已变更，自 " + at + "（服务器时间）起生效。" : "IB " + masked + " 的上级已变更，自 " + at + "（服务器时间）起生效。",
            self ? "Your upline IB has changed, effective " + at + " (server time)." : "The upline of IB " + masked + " has changed, effective " + at
                + " (server time)."));
      } catch (RuntimeException ex) {
        log.warn("{} E-27 门户站内信没发出去：{}", e.no(), ib, ex);
      }
    }
    Set<Long> staff = new LinkedHashSet<>();
    staff.add(e.initiatorStaffId());
    try {
      if (moved != null) {
        Long sales = customers.get(moved.customerId()).salesId();
        if (sales != null) staff.add(sales);
      }
    } catch (RuntimeException ex) {
      log.warn("{} E-27 读销售失败", e.no(), ex);
    }
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("no", e.no());
    params.put("ib", who);
    params.put("at", at);
    for (Long id : staff) {
      try {
        own.executeWithoutResult(s -> notices.add(id, "APPROVAL", "E-27", params, OBJ, e.no(), "E-27:" + e.no() + ":" + id));
      } catch (RuntimeException ex) {
        log.warn("{} E-27 员工站内信没发出去：{}", e.no(), id, ex);
      }
    }
  }
}
