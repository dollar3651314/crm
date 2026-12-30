package app.crm.ib.internal;

import app.crm.admin.api.StaffDirectory;
import app.crm.customer.api.CustomerNo;
import app.crm.customer.api.Customers;
import app.crm.customer.api.MaskedName;
import app.crm.ib.api.IbTrees;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.Notices;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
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
 * IB 申请结果的通知（说明书 32 的 E-22、E-23；审批事务提交之后另发，不在审批事务里普通读，LockOrder 规则 8）。
 * <ul>
 *   <li>E-22 通过：客户邮件 + 门户站内信"你已成为 IB"；上级 IB 门户站内信"新下级"；发起人、销售后台站内信；</li>
 *   <li>E-23 驳回：发起人、销售后台站内信（带原因）；客户不通知；邀请记录跟着申请单变"未通过"（邀请列表直接读申请单状态，不另写）。</li>
 * </ul>
 * 发不出去只记日志，不影响已生效的结构（通知不是生效的一部分）。同一张单同一人只一条（sourceKey）。
 */
@Component
public class IbApplyNotices {
  private static final Logger log = LoggerFactory.getLogger(IbApplyNotices.class);
  /** 后台站内信对象类型（点开跳到 IB 申请详情） */
  static final String OBJ = "ib_application";
  /** IB 申请审核权限（E-21 发给谁） */
  static final String REVIEW_PERM = "SP-08";

  /** 生成（发起 / 邀请注册的事务里发布）：E-21 给有 IB 申请审核权限（SP-08）的在职员工各一条 */
  public record Submitted(String no, long customerId, String source, Long inviterIbId) {}

  /** 通过（审批事务里发布） */
  public record Approved(String no, long customerId, long ibId, Long parentIbId, Long initiatorStaffId, Long salesId, Long inviterIbId, String promoCode) {}

  /** 驳回（审批事务里发布） */
  public record Rejected(String no, long customerId, Long initiatorStaffId, Long salesId, Long inviterIbId, String reason) {}

  private final Customers customers;
  private final IbTrees trees;
  private final Notices notices;
  private final TemplateMailer mailer;

  private final StaffDirectory staffDir;

  /**
   * 提交后回调里直接写的（站内信、发件箱）各自另开事务（#273 审查 🟡2，crm-regression-fix-a#3）：监听器在提交后、清理前跑，线程上还挂着刚提交完的连接，
   * 不开事务直接写会落进那条连接、回调全部跑完清理时才提交（arch/AfterCommitTxGuard 查）
   */
  private final TransactionTemplate own;

  public IbApplyNotices(Customers customers, IbTrees trees, Notices notices, TemplateMailer mailer, StaffDirectory staffDir, PlatformTransactionManager txm) {
    this.own = new TransactionTemplate(txm);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.staffDir = staffDir;
    this.customers = customers;
    this.trees = trees;
    this.notices = notices;
    this.mailer = mailer;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Submitted e) {
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("no", e.no());
    params.put("customer", customerNo(e.no(), e.customerId()));
    params.put("source", e.source());
    try {
      for (long id : staffDir.activeWithPerm(REVIEW_PERM)) {
        try {
          own.executeWithoutResult(s -> notices.add(id, "APPROVAL", "E-21", params, OBJ, e.no(), "E-21:" + e.no() + ":" + id));
        } catch (RuntimeException ex) {
          log.warn("{} E-21 站内信没发出去：{}", e.no(), id, ex);
        }
      }
    } catch (RuntimeException ex) {
      log.warn("{} E-21 查审核人失败", e.no(), ex);
    }
  }

  private String customerNo(String no, long customerId) {
    try {
      return CustomerNo.display(customers.get(customerId).no());
    } catch (RuntimeException ex) {
      log.warn("{} 读客户失败", no, ex);
      return String.valueOf(customerId);
    }
  }

  /** 申请人；读不到返回 null（E-22 只发员工） */
  private Customers.Customer applicant(Approved e) {
    try {
      return customers.get(e.customerId());
    } catch (RuntimeException ex) {
      log.warn("{} 读客户失败，E-22 只发员工", e.no(), ex);
      return null;
    }
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Approved e) {
    Customers.Customer c = applicant(e);
    if (c != null) {
      try {
        customers.inOwnTxLocked(c.id(), () -> customers.addNotice(c.id(), "E-22", "你已成为 IB", "You are now an IB", "你的 IB 申请已通过，推广码 " + e.promoCode() + "。",
            "Your IB application has been approved. Your referral code is " + e.promoCode() + "."));
      } catch (RuntimeException ex) {
        log.warn("{} 客户站内信没发出去", e.no(), ex);
      }
      try {
        if (c.email() != null && !c.email().isBlank()) {
          own.executeWithoutResult(s -> mailer.send(TemplateKey.CUST_IB_APPROVED, c.email(), MailVars.of().put("promoCode", e.promoCode())));
        }
      } catch (RuntimeException ex) {
        log.warn("{} 客户邮件没发出去", e.no(), ex);
      }
    }
    if (e.parentIbId() != null) {
      try {
        IbTrees.Node p = trees.nodes(List.of(e.parentIbId())).get(e.parentIbId());
        if (p != null) {
          // 给上级 IB 的信只给打码名，不给下级的客户号（说明书 36 MG-6、C162；#141 审查，同 E-11_FTD）
          String who = c == null ? "***" : MaskedName.of(c.name(), c.email());
          customers.inOwnTxLocked(p.customerId(), () -> customers.addNotice(p.customerId(), "E-22", "新下级", "New sub-IB", "你有了新的下级 IB（" + who + "）。", "You have a new sub-IB (" + who + ")."));
        }
      } catch (RuntimeException ex) {
        log.warn("{} 上级站内信没发出去", e.no(), ex);
      }
    }
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("no", e.no());
    params.put("customer", c == null ? String.valueOf(e.customerId()) : CustomerNo.display(c.no()));
    params.put("promoCode", e.promoCode());
    staff(e.no(), "E-22", params, e.initiatorStaffId(), e.salesId());
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Rejected e) {
    String who = customerNo(e.no(), e.customerId());
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("no", e.no());
    params.put("customer", who);
    params.put("reason", e.reason() == null ? "" : e.reason());
    staff(e.no(), "E-23", params, e.initiatorStaffId(), e.salesId());
  }

  /** 发起人、销售各一条（同一个人只一条） */
  private void staff(String no, String event, Map<String, Object> params, Long initiator, Long sales) {
    Set<Long> to = new LinkedHashSet<>();
    if (initiator != null) to.add(initiator);
    if (sales != null) to.add(sales);
    for (Long id : to) {
      try {
        own.executeWithoutResult(s -> notices.add(id, "APPROVAL", event, params, OBJ, no, event + ":" + no + ":" + id));
      } catch (RuntimeException ex) {
        log.warn("{} {} 员工站内信没发出去：{}", no, event, id, ex);
      }
    }
  }
}
