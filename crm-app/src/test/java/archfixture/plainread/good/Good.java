package archfixture.plainread.good;

import app.crm.approval.api.Approval;
import app.crm.approval.api.ApprovalTypeHandler;
import app.crm.approval.api.Reviewer;
import java.util.List;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 正例：
 * <ul>
 *   <li>B4-1 修好后的 applyPayout（705908b）：客户号在事务外读；事务里先锁钱包、锁出金单，第一次普通读（transition）在加锁之后，快照晚于加锁；</li>
 *   <li>出金处理器（WithdrawalApprovalHandler）：只拿客户号的普通读登记在 PLAIN_READ_OK，出金单用加锁读拿最新行作为 subject 交回，onApproved 不再读；</li>
 *   <li>快照定下后普通读一张本事务没锁的配置表（审批类型）：不报。</li>
 * </ul>
 */
class PayoutOk {
  WithdrawalRepoOk repo;
  FundsOk funds;
  TransactionTemplate tx;

  public boolean applyPayout(long id) {
    Object before = repo.byId(id);
    if (before == null) return false;
    return Boolean.TRUE.equals(tx.execute(s -> applyPayoutInTx(id, 1L)));
  }

  private boolean applyPayoutInTx(long id, long customerId) {
    repo.lockWallet(customerId);
    Object row = repo.lockForUpdate(id);
    funds.transition(id, "DONE");
    return row != null;
  }
}

class WithdrawalRepoOk {
  Db db;

  Object byId(long id) {
    return db.query("SELECT t.id, t.customer_id, t.status FROM fund_tx t WHERE t.id = ?", id);
  }

  void lockWallet(long customerId) {
    db.query("SELECT w.id FROM wallet w WHERE w.customer_id = ? FOR UPDATE OF w", customerId);
  }

  Object lockForUpdate(long id) {
    return db.query("SELECT t.id, t.customer_id, t.status, t.amount FROM fund_tx t WHERE t.id = ? FOR UPDATE OF t", id);
  }
}

class FundsOk {
  Db db;

  @Transactional
  public void transition(long id, String to) {
    db.query("SELECT t.id, t.status FROM fund_tx t WHERE t.id = ?", id);
    db.query("UPDATE fund_tx SET status = ? WHERE id = ? AND status = ?", to, id, "PAYING");
  }
}

class WithdrawHandlerOk implements ApprovalTypeHandler {
  WithdrawalRepoOk repo;

  @Override
  public String type() {
    return "FX_WITHDRAW";
  }

  @Override
  public Object lockSubject(Approval a) {
    long id = Long.parseLong(a.refId());
    repo.byId(id); // 只拿客户号（PLAIN_READ_OK 登记）
    repo.lockWallet(1L);
    return repo.lockForUpdate(id);
  }

  @Override
  public List<Long> involvedCustomers(Approval a) {
    return List.of();
  }

  @Override
  public void onApproved(Approval a, Reviewer by, Object subject) {}

  @Override
  public boolean notifiesOwnResult() {
    return true;
  }
}

class CenterOk {
  Db db;
  ApprovalTypeHandler h;

  @Transactional
  public void approve(long id) {
    Approval peek = peek(id);
    db.query("SELECT t.type, t.review_perm FROM approval_type t WHERE t.type = ?", "FX_WITHDRAW");
    Object subject = h.lockSubject(peek);
    db.query("SELECT a.id, a.status FROM approval a WHERE a.id = ? FOR UPDATE OF a", id);
    db.query("SELECT t.deadline_minutes FROM approval_type t WHERE t.type = ?", "FX_WITHDRAW");
    h.onApproved(peek, null, subject);
  }

  Approval peek(long id) {
    db.query("SELECT a.id, a.type, a.ref_id FROM approval a WHERE a.id = ?", id);
    return null;
  }
}
