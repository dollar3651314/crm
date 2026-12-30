package app.crm.rebate.internal;

import app.crm.customer.api.Customers;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.math.BigDecimal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 提佣给 IB 的通知（第 5 批 B5-4；说明书 32 的 E-29、E-30）。事务提交后发（不在审批事务里普通读客户表），发不出去只记日志，不影响钱：
 * <ul>
 *   <li>E-29 已提交：站内信；驳回：站内信 + 邮件（写原因）；到账：站内信"已到你的钱包"，主钱包有欠款先还时写"已归还欠款 x"（R-11-14、S-Q31）。</li>
 *   <li>E-30 佣金钱包欠款归还：驳回 / 撤回解冻回来的钱先还了佣金钱包欠款时，站内信"已归还佣金钱包欠款 x"（S-Q39）。</li>
 * </ul>
 * 财务的角标由审批中心按待领取数给，这里不另发。
 */
@Component
public class CommissionWithdrawalNotices {
  private static final Logger log = LoggerFactory.getLogger(CommissionWithdrawalNotices.class);

  public enum Kind { SUBMITTED, REJECTED, ARRIVED, WITHDRAWN }

  /** repaid：到账时主钱包还的欠款；驳回 / 撤回时佣金钱包还的欠款 */
  public record Event(Kind kind, long customerId, BigDecimal amount, String reason, BigDecimal repaid) {}

  private final Customers customers;
  private final TemplateMailer mailer;

  /**
   * 提交后回调里直接写的（站内信、发件箱）各自另开事务（#273 审查 🟡2，crm-regression-fix-a#3）：监听器在提交后、清理前跑，线程上还挂着刚提交完的连接，
   * 不开事务直接写会落进那条连接、回调全部跑完清理时才提交（arch/AfterCommitTxGuard 查）
   */
  private final TransactionTemplate own;

  public CommissionWithdrawalNotices(Customers customers, TemplateMailer mailer, PlatformTransactionManager txm) {
    this.own = new TransactionTemplate(txm);
    this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.customers = customers;
    this.mailer = mailer;
  }

  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void on(Event e) {
    String amount = CommissionWithdrawalService.money(e.amount());
    boolean repaid = e.repaid() != null && e.repaid().signum() > 0;
    String rep = repaid ? CommissionWithdrawalService.money(e.repaid()) : null;
    try {
      switch (e.kind()) {
        case SUBMITTED -> customers.inOwnTxLocked(e.customerId(), () -> customers.addNotice(e.customerId(), "E-29", "提佣已提交", "Commission withdrawal submitted",
            "你的提佣申请已提交：" + amount + " USDT，已从佣金钱包冻结，财务审核后转入你的 crm 钱包。",
            "Your commission withdrawal of " + amount + " USDT has been submitted and is on hold in your commission wallet. It will go to your crm wallet once finance approves it."));
        case ARRIVED -> customers.inOwnTxLocked(e.customerId(), () -> customers.addNotice(e.customerId(), "E-29", "提佣已到你的钱包", "Commission withdrawal credited",
            "提佣 " + amount + " USDT 已到你的钱包" + (repaid ? "，已归还欠款 " + rep + " USDT" : "") + "。",
            "Your commission withdrawal of " + amount + " USDT has arrived in your wallet" + (repaid ? "; " + rep + " USDT was used to repay your debt" : "") + "."));
        case REJECTED -> {
          String why = e.reason() == null ? "请联系客服" : e.reason();
          customers.inOwnTxLocked(e.customerId(), () -> customers.addNotice(e.customerId(), "E-29", "提佣已驳回", "Commission withdrawal rejected",
              "你的提佣申请（" + amount + " USDT）已驳回：" + why + "。金额已退回佣金钱包。",
              "Your commission withdrawal of " + amount + " USDT was rejected: " + why + ". The amount has been returned to your commission wallet."));
          own.executeWithoutResult(s -> mailer.send(TemplateKey.CUST_CWD_REJECTED, customers.get(e.customerId()).email(),
              MailVars.of().put("amount", amount).put("reason", why)));
        }
        case WITHDRAWN -> { }
      }
      if (repaid && (e.kind() == Kind.REJECTED || e.kind() == Kind.WITHDRAWN)) {
        customers.inOwnTxLocked(e.customerId(), () -> customers.addNotice(e.customerId(), "E-30", "佣金钱包欠款已归还", "Commission wallet debt repaid",
            "已归还佣金钱包欠款 " + rep + " USDT。", "Commission wallet debt of " + rep + " USDT has been repaid."));
      }
    } catch (RuntimeException ex) {
      log.warn("提佣通知没发出去：{} customer={}", e.kind(), e.customerId(), ex);
    }
  }
}
