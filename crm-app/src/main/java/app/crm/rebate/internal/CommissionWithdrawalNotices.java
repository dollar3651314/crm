package app.crm.rebate.internal;

import app.crm.customer.api.Customers;
import app.crm.notify.api.MailVars;
import app.crm.notify.api.TemplateKey;
import app.crm.notify.api.TemplateMailer;
import java.math.BigDecimal;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 提佣给 IB 的通知（第 5 批 B5-4；说明书 32 的 E-29、E-30）。<b>和提佣单改状态在同一个事务里</b>同步写（普通 {@code @EventListener}，资金 1 / 通知 1 第二步；
 * 以前是提交后另开事务、发不出去只记日志）：发布事件的几处（提交、撤回、审批通过 / 驳回、到账回调）事务第一句都锁了这位 IB 的客户行，这里不再加锁；
 * 站内信 + 发件箱写失败往外抛，提佣单、钱包整个回滚，提交了通知就一定在。没有事务直接抛异常（防止哪天有人在事务外发这个事件）：
 * <ul>
 *   <li>E-29 已提交：站内信；驳回：站内信 + 邮件（写原因）；到账：站内信"已到你的钱包"，主钱包有欠款先还时写"已归还欠款 x"（R-11-14、S-Q31）。</li>
 *   <li>E-30 佣金钱包欠款归还：驳回 / 撤回解冻回来的钱先还了佣金钱包欠款时，站内信"已归还佣金钱包欠款 x"（S-Q39）。</li>
 * </ul>
 * 财务的角标由审批中心按待领取数给，这里不另发。
 */
@Component
public class CommissionWithdrawalNotices {
  public enum Kind { SUBMITTED, REJECTED, ARRIVED, WITHDRAWN }

  /** repaid：到账时主钱包还的欠款；驳回 / 撤回时佣金钱包还的欠款 */
  public record Event(Kind kind, long customerId, BigDecimal amount, String reason, BigDecimal repaid) {}

  private final Customers customers;
  private final TemplateMailer mailer;

  public CommissionWithdrawalNotices(Customers customers, TemplateMailer mailer) {
    this.customers = customers;
    this.mailer = mailer;
  }

  @EventListener
  public void on(Event e) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("CommissionWithdrawalNotices.Event 要在提佣单的事务里发出（通知和提佣单同一个事务）");
    }
    String amount = CommissionWithdrawalService.money(e.amount());
    boolean repaid = e.repaid() != null && e.repaid().signum() > 0;
    String rep = repaid ? CommissionWithdrawalService.money(e.repaid()) : null;
    switch (e.kind()) {
      case SUBMITTED -> customers.addNotice(e.customerId(), "E-29", "提佣已提交", "Commission withdrawal submitted",
          "你的提佣申请已提交：" + amount + " USDT，已从佣金钱包冻结，财务审核后转入你的 crm 钱包。",
          "Your commission withdrawal of " + amount + " USDT has been submitted and is on hold in your commission wallet. It will go to your crm wallet once finance approves it.");
      case ARRIVED -> customers.addNotice(e.customerId(), "E-29", "提佣已到你的钱包", "Commission withdrawal credited",
          "提佣 " + amount + " USDT 已到你的钱包" + (repaid ? "，已归还欠款 " + rep + " USDT" : "") + "。",
          "Your commission withdrawal of " + amount + " USDT has arrived in your wallet" + (repaid ? "; " + rep + " USDT was used to repay your debt" : "") + ".");
      case REJECTED -> {
        String why = e.reason() == null ? "请联系客服" : e.reason();
        customers.addNotice(e.customerId(), "E-29", "提佣已驳回", "Commission withdrawal rejected",
            "你的提佣申请（" + amount + " USDT）已驳回：" + why + "。金额已退回佣金钱包。",
            "Your commission withdrawal of " + amount + " USDT was rejected: " + why + ". The amount has been returned to your commission wallet.");
        mailer.send(TemplateKey.CUST_CWD_REJECTED, customers.get(e.customerId()).email(), MailVars.of().put("amount", amount).put("reason", why));
      }
      case WITHDRAWN -> { }
    }
    if (repaid && (e.kind() == Kind.REJECTED || e.kind() == Kind.WITHDRAWN)) {
      customers.addNotice(e.customerId(), "E-30", "佣金钱包欠款已归还", "Commission wallet debt repaid",
          "已归还佣金钱包欠款 " + rep + " USDT。", "Commission wallet debt of " + rep + " USDT has been repaid.");
    }
  }
}
