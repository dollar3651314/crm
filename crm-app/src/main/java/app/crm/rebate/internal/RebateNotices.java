package app.crm.rebate.internal;

import app.crm.approval.api.Approval;
import app.crm.customer.api.Customers;
import app.crm.ib.api.IbTrees;
import app.crm.notify.api.Notices;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 复核通过后的通知（审批事务提交之后另发，不在审批事务里普通读，LockOrder 规则 8）：
 * <ul>
 *   <li>E-25 额度生效（说明书 32）：这次涉及的 IB（用这个方案的 / 链上的 / 整棵子树）各一条门户站内信"额度已更新，自 hh:mm:ss（服务器时间）起按新额度"；</li>
 *   <li>方案新加格子、已有的链没填（R-09-13、AC-09-63）：给提交人一条汇总站内信"方案 x 新加格子 y，n 条链没填"。</li>
 * </ul>
 * 发不出去只记日志，不影响已生效的版本（通知不是生效的一部分）。
 */
@Component
public class RebateNotices {
  private static final Logger log = LoggerFactory.getLogger(RebateNotices.class);
  static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
  /** 汇总提醒的员工通知编号（R-09-13；Amos 2026-12-20 定为正式编号，说明书 32 章通知表补这一行）。通知中心文案见后台 notices.rbCell */
  static final String UNFILLED_EVENT = "RB-CELL";

  /** 复核通过（审批事务里发布，提交后处理） */
  public record Effective(String approvalNo, String type, long planId, Collection<Long> ibIds, LocalDateTime server, String initiatorType, Long initiatorId,
      List<String> addedCells, int unfilledChains) {}

  private final IbTrees trees;
  private final Customers customers;
  private final Notices notices;
  private final PlanRepo plans;

  /**
   * 提交后回调里直接写的（站内信、发件箱）各自另开事务（#273 审查 🟡2，crm-regression-fix-a#3）：监听器在提交后、清理前跑，线程上还挂着刚提交完的连接，
   * 不开事务直接写会落进那条连接、回调全部跑完清理时才提交（arch/AfterCommitTxGuard 查）
   */
  private final TransactionTemplate own;

  public RebateNotices(IbTrees trees, Customers customers, Notices notices, PlanRepo plans, PlatformTransactionManager txm) {
    this.own = new TransactionTemplate(txm);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.trees = trees;
    this.customers = customers;
    this.notices = notices;
    this.plans = plans;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Effective e) {
    String at = e.server().format(HMS);
    for (IbTrees.Node n : trees.nodes(e.ibIds()).values()) {
      try {
        customers.inOwnTxLocked(n.customerId(), () -> customers.addNotice(n.customerId(), "E-25", "额度已更新", "Rebate quota updated", "额度已更新，自 " + at + "（服务器时间）起按新额度",
            "Your rebate quota has been updated. The new quota applies from " + at + " (server time)."));
      } catch (RuntimeException ex) {
        log.warn("{} 额度生效站内信没发出去：IB {}", e.approvalNo(), n.id(), ex);
      }
    }
    if (!e.addedCells().isEmpty() && e.unfilledChains() > 0 && Approval.BY_STAFF.equals(e.initiatorType()) && e.initiatorId() != null) {
      try {
        PlanRepo.Plan p = plans.plan(e.planId());
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("no", e.approvalNo());
        params.put("plan", p == null ? String.valueOf(e.planId()) : p.name());
        params.put("cells", String.join("、", e.addedCells()));
        params.put("chains", String.valueOf(e.unfilledChains()));
        own.executeWithoutResult(s -> notices.add(e.initiatorId(), "REBATE", UNFILLED_EVENT, params, RebateService.OBJ_PLAN, String.valueOf(e.planId()),
            UNFILLED_EVENT + ":" + e.approvalNo()));
      } catch (RuntimeException ex) {
        log.warn("{} 新加格子汇总提醒没发出去", e.approvalNo(), ex);
      }
    }
  }
}
