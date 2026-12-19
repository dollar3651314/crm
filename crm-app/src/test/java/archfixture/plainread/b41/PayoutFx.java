package archfixture.plainread.b41;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 反例 2：外包 B4-1 第 2 轮改前的 WithdrawalPayoutService#applyPayoutInTx（705908b 之前）。
 * 事务里先普通读出金单（快照定在这里）、锁钱包、锁出金单，再调 transition——它普通读出金单拿到快照里的旧状态，条件更新改 0 行，契约 C-4 偶发 409。
 */
class PayoutFx {
  WithdrawalRepoFx repo;
  FundsFx funds;
  TransactionTemplate tx;

  public boolean applyPayout(long id) {
    return Boolean.TRUE.equals(tx.execute(s -> applyPayoutInTx(id)));
  }

  private boolean applyPayoutInTx(long id) {
    Object peek = repo.byId(id);
    repo.lockWallet(1L);
    Object row = repo.lockForUpdate(id);
    funds.transition(id, "DONE");
    return peek != null && row != null;
  }
}

class WithdrawalRepoFx {
  Db db;

  Object byId(long id) {
    return db.query("SELECT t.id, t.customer_id, t.status FROM fund_tx t WHERE t.id = ? AND t.type = 'WITHDRAW'", id); // READ-PEEK
  }

  void lockWallet(long customerId) {
    db.query("SELECT w.id FROM wallet w WHERE w.customer_id = ? FOR UPDATE OF w", customerId);
  }

  Object lockForUpdate(long id) {
    return db.query("SELECT t.id, t.status FROM fund_tx t WHERE t.id = ? FOR UPDATE OF t", id); // LOCK-WD
  }
}

class FundsFx {
  Db db;

  /** FundTxServiceImpl#transition 的样子：普通读当前状态，再按读到的状态条件更新 */
  @Transactional
  public void transition(long id, String to) {
    db.query("SELECT t.id, t.status FROM fund_tx t WHERE t.id = ?", id); // READ-TRANSITION
    db.query("UPDATE fund_tx SET status = ? WHERE id = ? AND status = ?", to, id, "PAYING");
  }
}
